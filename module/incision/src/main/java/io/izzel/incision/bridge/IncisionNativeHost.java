package io.izzel.incision.bridge;

import java.lang.reflect.Method;

/**
 * One isolated JNI image per native lifetime. This class is defined by a JDK
 * loader with no application parent. Do not introduce nested classes, Kotlin
 * dependencies or references to a plugin after the canonical bridge takes over.
 */
public final class IncisionNativeHost {
    private IncisionNativeHost() {}

    private static volatile Method callback;
    private static final ThreadLocal<Boolean> entering = new ThreadLocal<>();

    public static boolean start(String path, Method initialCallback) {
        // JNI_OnLoad resolves the declaring class in System.load's caller loader.
        String key = "incision.jvmti.class";
        synchronized (key.intern()) {
            String previous = System.setProperty(key, IncisionNativeHost.class.getName());
            try {
                System.load(path);
            } finally {
                if (previous == null) System.clearProperty(key);
                else System.setProperty(key, previous);
            }
        }
        if (!nInit(IncisionNativeHost.class)) return false;
        callback = initialCallback;
        return true;
    }

    public static void bind(Method canonicalTransform) {
        callback = canonicalTransform;
    }

    private static byte[] onClassFileLoad(ClassLoader loader, String name, byte[] bytes) throws ReflectiveOperationException {
        Method transform = callback;
        if (transform == null || entering.get() != null) return null;
        entering.set(Boolean.TRUE);
        try {
            return (byte[]) transform.invoke(null, loader, name, bytes);
        } finally {
            entering.remove();
        }
    }

    /** Temporary registration with the original Bridge protocol; never transform twice. */
    public static byte[] onSharedClassFileLoad(ClassLoader loader, String name, byte[] bytes) { return null; }

    public static Object sharedNativeInvoke(String operation, Object[] args) {
        switch (operation) {
            case "loadedClassCount": return nLoadedClassCount((String) args[0]);
            case "retransformByName": return nRetransformByName((String) args[0]);
            case "defineClass": return nDefineClass((ClassLoader) args[0], (String) args[1], (byte[]) args[2]);
            case "cacheOriginal": return nCacheOriginal((String) args[0], (byte[]) args[1]);
            case "getCachedOriginal": return nGetCachedOriginal((String) args[0]);
            case "extractClassBytes": return nExtractClassBytes((Class<?>) args[0]);
            case "purgeCache": nPurgeCache((String) args[0]); return null;
            case "fieldGet": return nFieldGet(args[0], (Class<?>) args[1], (String) args[2], (String) args[3]);
            case "fieldSet": nFieldSet(args[0], (Class<?>) args[1], (String) args[2], (String) args[3], args[4]); return null;
            case "staticFieldGet": return nStaticFieldGet((Class<?>) args[0], (String) args[1], (String) args[2]);
            case "staticFieldSet": nStaticFieldSet((Class<?>) args[0], (String) args[1], (String) args[2], args[3]); return null;
            case "invokeMethod": return nInvokeMethod(args[0], (Class<?>) args[1], (String) args[2], (String) args[3], (Object[]) args[4]);
            case "dispose": callback = null; nDispose(); return null;
            default: throw new IllegalArgumentException("Unsupported shared native operation: " + operation);
        }
    }

    // Must match the existing 16-entry g_methods table verbatim.
    private static native boolean nInit(Class<?> backend);
    private static native boolean nRetransform(Class<?> target);
    private static native int nRetransformByName(String name);
    private static native int nLoadedClassCount(String name);
    private static native boolean nAvailable();
    private static native void nDispose();
    private static native Class<?> nDefineClass(ClassLoader loader, String name, byte[] bytes);
    private static native boolean nCacheOriginal(String name, byte[] bytes);
    private static native byte[] nGetCachedOriginal(String name);
    private static native byte[] nExtractClassBytes(Class<?> target);
    private static native void nPurgeCache(String name);
    private static native Object nFieldGet(Object self, Class<?> owner, String name, String desc);
    private static native void nFieldSet(Object self, Class<?> owner, String name, String desc, Object value);
    private static native Object nStaticFieldGet(Class<?> owner, String name, String desc);
    private static native void nStaticFieldSet(Class<?> owner, String name, String desc, Object value);
    private static native Object nInvokeMethod(Object self, Class<?> owner, String name, String desc, Object[] args);
}
