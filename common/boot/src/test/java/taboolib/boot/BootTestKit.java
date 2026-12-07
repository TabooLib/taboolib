package taboolib.boot;

import com.sun.net.httpserver.HttpServer;
import taboolib.boot.MavenRepository.Artifact;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 测试公共夹具：内存 HTTP Maven 仓库、动态 JAR 编译器与模拟类加载器。
 */
final class BootTestKit {

    private BootTestKit() {
    }

    static byte[] buildJar(Path tempDir, String className, String source, Map<String, String> resources) throws Exception {
        return buildJar(tempDir, className, source, resources, null);
    }

    static byte[] buildJar(Path tempDir, String className, String source, Map<String, String> resources, File cp) throws Exception {
        Path work = Files.createTempDirectory(tempDir, "compile");
        Path srcFile = work.resolve(className.replace('.', '/') + ".java");
        Files.createDirectories(srcFile.getParent());
        Files.write(srcFile, source.getBytes(StandardCharsets.UTF_8));
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK compiler required");

        List<String> args = new ArrayList<>();
        if (cp != null) {
            args.add("-cp");
            args.add(cp.getAbsolutePath());
        }
        args.add("-d");
        args.add(work.toString());
        args.add(srcFile.toString());
        assertEquals(0, compiler.run(null, null, null, args.toArray(new String[0])));

        String entryName = className.replace('.', '/') + ".class";
        byte[] classBytes = Files.readAllBytes(work.resolve(entryName));
        File jarFile = work.resolve("out.jar").toFile();
        try (JarOutputStream jos = new JarOutputStream(new FileOutputStream(jarFile))) {
            jos.putNextEntry(new JarEntry(entryName));
            jos.write(classBytes);
            jos.closeEntry();
            if (resources != null) {
                for (Map.Entry<String, String> e : resources.entrySet()) {
                    jos.putNextEntry(new JarEntry(e.getKey()));
                    jos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                    jos.closeEntry();
                }
            }
        }
        return Files.readAllBytes(jarFile.toPath());
    }

    static final class FakeBukkitPluginLoader extends URLClassLoader {

        private final ClassLoader libraryLoader;

        FakeBukkitPluginLoader(ClassLoader libraryLoader, ClassLoader parent) {
            this(libraryLoader, parent, new URL[0]);
        }

        FakeBukkitPluginLoader(ClassLoader libraryLoader, ClassLoader parent, URL[] urls) {
            super(urls, parent);
            this.libraryLoader = libraryLoader;
        }

        ClassLoader getLibraryLoader() {
            return libraryLoader;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("plugina.") || name.startsWith("taboolib.boot.")) {
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    c = findClass(name);
                }
                if (resolve) {
                    resolveClass(c);
                }
                return c;
            }
            if (!name.startsWith("java.") && libraryLoader != null) {
                try {
                    return libraryLoader.loadClass(name);
                } catch (ClassNotFoundException ignored) {
                }
            }
            return super.loadClass(name, resolve);
        }

        @Override
        public URL getResource(String name) {
            URL url = super.getResource(name);
            if (url != null) {
                return url;
            }
            return libraryLoader != null ? libraryLoader.getResource(name) : null;
        }

        @Override
        public Enumeration<URL> getResources(String name) throws IOException {
            Map<String, URL> out = new LinkedHashMap<>();
            collect(super.getResources(name), out);
            if (libraryLoader != null) {
                collect(libraryLoader.getResources(name), out);
            }
            return Collections.enumeration(out.values());
        }

        private static void collect(Enumeration<URL> e, Map<String, URL> out) {
            while (e != null && e.hasMoreElements()) {
                URL u = e.nextElement();
                out.putIfAbsent(u.toExternalForm(), u);
            }
        }
    }

    static final class ChildFirstLoader extends URLClassLoader {

        ChildFirstLoader(URL[] urls, ClassLoader parent) {
            super(urls, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("taboolib.boot.")) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) {
                    loaded = findClass(name);
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
            return super.loadClass(name, resolve);
        }
    }

    static final class RepoServer implements AutoCloseable {

        private final HttpServer server;
        private final Map<String, byte[]> files = new ConcurrentHashMap<>();
        private final Map<String, String> redirects = new ConcurrentHashMap<>();
        private final Map<String, Integer> redirectCodes = new ConcurrentHashMap<>();
        private final Map<String, String> htmlPages = new ConcurrentHashMap<>();
        private final Map<String, Integer> statuses = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
        private final AtomicInteger total = new AtomicInteger();

        RepoServer() throws IOException {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.setExecutor(Executors.newCachedThreadPool());
            this.server.createContext("/", ex -> {
                String path = ex.getRequestURI().getPath();
                total.incrementAndGet();
                hits.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
                Integer status = statuses.get(path);
                if (status != null) {
                    ex.sendResponseHeaders(status, -1);
                    ex.close();
                    return;
                }
                String loc = redirects.get(path);
                if (loc != null) {
                    if (!loc.isEmpty()) {
                        ex.getResponseHeaders().add("Location", loc);
                    }
                    ex.sendResponseHeaders(redirectCodes.getOrDefault(path, 302), -1);
                    ex.close();
                    return;
                }
                String html = htmlPages.get(path);
                if (html != null) {
                    byte[] body = html.getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
                    ex.sendResponseHeaders(200, body.length);
                    ex.getResponseBody().write(body);
                    ex.close();
                    return;
                }
                byte[] data = files.get(path);
                if (data == null) {
                    ex.sendResponseHeaders(404, -1);
                } else {
                    ex.sendResponseHeaders(200, data.length);
                    ex.getResponseBody().write(data);
                }
                ex.close();
            });
            this.server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void put(String path, byte[] data) {
            files.put(path, data);
        }

        void putText(String path, String text) {
            files.put(path, text.getBytes(StandardCharsets.UTF_8));
        }

        void putHtml(String path, String html) {
            htmlPages.put(path, html);
        }

        void redirect(String from, String to) {
            redirect(from, to, 302);
        }

        void redirect(String from, String to, int code) {
            redirects.put(from, to);
            redirectCodes.put(from, code);
        }

        void status(String path, int code) {
            statuses.put(path, code);
        }

        void putWithSha1(String path, byte[] data) {
            files.put(path, data);
            files.put(path + ".sha1", Artifact.sha1(data).getBytes(StandardCharsets.UTF_8));
        }

        void putPom(String path, String xml) {
            putWithSha1(path, xml.getBytes(StandardCharsets.UTF_8));
        }

        int hits(String path) {
            AtomicInteger c = hits.get(path);
            return c != null ? c.get() : 0;
        }

        int totalHits() {
            return total.get();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
