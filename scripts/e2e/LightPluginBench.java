import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.objectweb.asm.*;
import taboolib.common.LifeCycle;
import taboolib.common.light.*;
import taboolib.platform.BukkitRuntime;
import taboolib.platform.LightPluginTest;

import java.io.*;
import java.lang.ref.WeakReference;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import java.util.logging.Logger;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Run with the platform-bukkit printTestClasspath in a fresh scratch working directory. */
public class LightPluginBench {
    static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
    static void jar(Path file, int index, boolean fanout) throws Exception {
        String id = "lp" + index, pkg = "probe." + id;
        ClassWriter bytes = new ClassWriter(0);
        bytes.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, pkg.replace('.', '/') + "/Marker", null, "java/lang/Object", null);
        bytes.visitEnd();
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(file))) {
            out.putNextEntry(new JarEntry(pkg.replace('.', '/') + "/Marker.class")); out.write(bytes.toByteArray());
            out.putNextEntry(new JarEntry("META-INF/taboolib/manifest.properties"));
            out.write(("runtime-mode=shared\nseries=6.5\nversion=6.5.0\nplugin-id="+id+"\nplugin-package="+pkg+"\nplugin-version=1.0\n" + (fanout && index != 0 ? "plugin-depends=lp0\n" : "")).getBytes(UTF_8));
        }
    }
    static Plugin host(File data) {
        PluginDescriptionFile desc = new PluginDescriptionFile("BenchHost", "1", "probe.host.Main");
        return (Plugin)Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class[]{Plugin.class}, (self,m,a) -> {
            switch(m.getName()) {
                case "getName": return "BenchHost"; case "getDescription": return desc; case "getDataFolder": return data;
                case "getLogger": return Logger.getLogger("BenchHost"); case "isEnabled": return true; case "getServer": return Bukkit.getServer();
                case "equals": return self == a[0]; case "hashCode": return System.identityHashCode(self); case "toString": return "BenchHost";
                default: return null;
            }
        });
    }
    static long elapsed(long t) { return System.nanoTime()-t; }
    static void cycles(Path work, int n, int repeats, boolean fanout, List<WeakReference<ClassLoader>> refs, PrintWriter csv) throws Exception {
        Path dir = Files.createDirectories(work.resolve("plugins"));
        for(int i=0;i<n;i++) jar(dir.resolve("lp"+i+".jar"),i,fanout);
        Path marker = work.resolve("host.jar"); jar(marker,n,false);
        try(URLClassLoader cl = new URLClassLoader(new URL[]{marker.toUri().toURL()}, LightPluginBench.class.getClassLoader())) {
            var session = BukkitRuntime.createAndAttach(host(work.toFile()),"BenchHost","1",work.toFile(),marker.toFile(),cl,"probe.host");
            try {
                for(var stage : List.of(LifeCycle.CONST,LifeCycle.INIT,LifeCycle.LOAD,LifeCycle.ENABLE,LifeCycle.ACTIVE)) session.lifeCycle(stage);
                var c = LightPluginContainer.of(session.getContext(),dir.toFile());
                long t=System.nanoTime(); var loaded=c.loadAll(); long ns=elapsed(t);
                check(loaded.size()==n && loaded.stream().allMatch(LightPluginResult::getSuccess),"loadAll: "+loaded);
                csv.println("loadAll,0,"+ns); loaded=null;
                for(int j=0;j<n;j++) refs.add(new WeakReference<>(c.get("lp"+j).getClassLoader()));
                for(int i=0;i<repeats;i++) {
                    String id="lp"+(fanout?0:i%n); var before=c.get(id).getClassLoader();
                    t=System.nanoTime(); var r=c.reload(id); ns=elapsed(t);
                    check(r.getSuccess() && c.get(id).getClassLoader()!=before && c.list().size()==n,r.getMessage());
                    if(fanout) { for(var p:c.list()) { int idx=Integer.parseInt(p.getId().substring(2)); check(refs.get(i*n+idx).get()!=p.getClassLoader(),"stale fanout loader"); }
                        for(int j=0;j<n;j++) refs.add(new WeakReference<>(c.get("lp"+j).getClassLoader()));
                    } else refs.add(new WeakReference<>(c.get(id).getClassLoader()));
                    csv.println("reload,"+i+","+ns);
                }
                t=System.nanoTime(); c.close(); csv.println("close,0,"+elapsed(t)); check(c.list().isEmpty(),"not empty after close");
            } finally {session.lifeCycle(LifeCycle.DISABLE);}
        }
    }
    public static void main(String[] args) throws Exception {
        int n=Integer.parseInt(args[0]), repeats=Integer.parseInt(args[1]); boolean fanout=Boolean.parseBoolean(args[2]);
        LightPluginTest.ensureMockBukkitServer();
        try(var csv=new PrintWriter(args[3],"UTF-8")) {
            csv.println("operation,index,ns"); var refs=new ArrayList<WeakReference<ClassLoader>>();
            cycles(Paths.get(".").toAbsolutePath(),n,repeats,fanout,refs,csv);
            long deadline=System.nanoTime()+8_000_000_000L;
            while(refs.stream().anyMatch(r->r.get()!=null) && System.nanoTime()<deadline) {System.gc(); Thread.sleep(60);}
            long live=refs.stream().filter(r->r.get()!=null).count();
            String[] files=new File("plugins/.runtime").list();check(files!=null,"staging directory missing");
            System.out.printf("BENCH refs=%d live=%d staged=%d jvm=%s heap=%d%n",refs.size(),live,files.length,System.getProperty("java.runtime.version"),Runtime.getRuntime().maxMemory());
            check(live==0 && files.length==0,"retention gate failed");
        }
    }
}
