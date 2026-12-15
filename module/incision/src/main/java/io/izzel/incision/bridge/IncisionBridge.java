package io.izzel.incision.bridge;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Incision 字节码桥 — 所有被 incision 织入的 INVOKESTATIC 调用都指向这里。
 *
 * 设计背景：
 * TabooLib Gradle 插件 (<code>io.izzel.taboolib</code>) 的 RelocateRemapper 会在
 * 打包阶段把 <code>taboolib.*</code> 前缀重定向为 <code>&lt;user.group&gt;.taboolib.*</code>。
 * 如果桥类放在 <code>taboolib.module.incision.*</code>，每个插件最终 jar 中的桥
 * 会变成不同类，无法跨插件共享。
 *
 * 因此桥必须位于 <b>taboolib.* 之外</b> 的包（本类位于 <code>io.izzel.incision.bridge</code>），
 * 并且用 Java 编写以避免 Kotlin 运行时依赖（Kotlin 同样会被 <code>kotlin.*</code> 重定向）。
 *
 * 解析顺序：
 * <ol>
 *   <li>按目标签名查找声明该切术的 TheatreDispatcher；</li>
 *   <li>旧调用方未登记目标时，才按 defining ClassLoader 或唯一 lease 回退；</li>
 *   <li>本地没有可用路由时再交给系统 ClassLoader 上的 Gate。</li>
 * </ol>
 *
 * 本类通过反射跨 ClassLoader 调用 dispatch，避免类型一致性问题。
 */
public final class IncisionBridge {

    private IncisionBridge() {}

    private static final Object BYPASS_MISS = new Object();
    private static final Object[] NO_ARGS = new Object[0];
    private static final ConcurrentHashMap<String, Integer> ids = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, String> signatures = new ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger nextId = new java.util.concurrent.atomic.AtomicInteger();
    private static final ConcurrentHashMap<Method, MethodHandle> handles = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, List<Method>> publishedRoutes = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Object> mergedPlans = new ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicLong epoch = new java.util.concurrent.atomic.AtomicLong();

    public static long routeEpoch() { return epoch.get(); }
    public static void invalidatePlans() { epoch.incrementAndGet(); mergedPlans.clear(); }
    public static Object combinedPlan(String signature) { return mergedPlans.get(signature); }
    public static synchronized void rememberPlan(String signature, long version, Object plan) {
        if (routeEpoch() == version) {
            mergedPlans.put(signature, plan);
            if (routeEpoch() != version) mergedPlans.remove(signature, plan);
        }
    }

    // IDs never get reassigned. Bound the table for plugins generating arbitrary transient Site names.
    public static int routeId(String signature) {
        if (ids.size() >= 65536) return -1;
        return ids.computeIfAbsent(signature, key -> {
            int id = nextId.incrementAndGet();
            signatures.put(id, key);
            return id;
        });
    }

    public static String routeSignature(int id) { return signatures.get(id); }
    public static Object dispatch(Class<?> owner, int id, Object self, Object[] args) {
        return dispatch(owner, signatures.get(id), self, args == null ? NO_ARGS : args);
    }
    public static Object[] dispatchOutcome(Class<?> owner, int id, Object self, Object[] args) throws Throwable {
        return dispatchOutcome(owner, signatures.get(id), self, args == null ? NO_ARGS : args);
    }
    public static Object dispatchBypass(Class<?> owner, int id, Object self, Object[] args) {
        return dispatchBypass(owner, signatures.get(id), self, args == null ? NO_ARGS : args);
    }
    private static final ThreadLocal<java.util.ArrayDeque<Map.Entry<String, Map<Object, Object>>>> shareFrames = new ThreadLocal<>();

    public static void enterShare(String sig) {
        java.util.ArrayDeque<Map.Entry<String, Map<Object, Object>>> stack = shareFrames.get();
        if (stack == null) {
            stack = new java.util.ArrayDeque<>();
            shareFrames.set(stack);
        }
        stack.push(new java.util.AbstractMap.SimpleImmutableEntry<>(sig, new java.util.IdentityHashMap<>()));
    }

    public static Map<Object, Object> currentShare(String sig) {
        java.util.ArrayDeque<Map.Entry<String, Map<Object, Object>>> stack = shareFrames.get();
        return stack != null && !stack.isEmpty() && sig.equals(stack.peek().getKey()) ? stack.peek().getValue() : null;
    }

    public static void exitShare() {
        java.util.ArrayDeque<Map.Entry<String, Map<Object, Object>>> stack = shareFrames.get();
        if (stack != null && !stack.isEmpty()) stack.pop();
        if (stack == null || stack.isEmpty()) shareFrames.remove();
    }

    // No application-defined container crosses the bootstrap boundary. Each published value is immutable.
    private static final ConcurrentHashMap<String, Object[]> ownerPlans = new ConcurrentHashMap<>();
    public static ConcurrentHashMap<String, Object[]> sharedPlansV1() { return ownerPlans; }
    public static String[] capabilitiesV1() {
        return new String[]{"continuation-v1", "site-plan-v1", "share-v1", "nullable-v1", "numeric-route-v1"};
    }

    /** 只传递 JDK 类型；bootstrap 只部署本类，不能依赖额外的内部类。 */
    private static final Map<Class<?>, Method> coordinators = new ConcurrentHashMap<>();

    private static void discoverCoordinator(Class<?> dispatcher) {
        if (coordinators.containsKey(dispatcher)) return;
        try {
            Method entry = dispatcher.getMethod("coordinateV1", List.class, Class.class, String.class, Object.class, Object[].class);
            try {
                handles.put(entry, MethodHandles.publicLookup().unreflect(entry));
                Method flat = dispatcher.getMethod("dispatchFlat", String.class, Object.class, Object[].class);
                handles.put(pickDispatchMethod(dispatcher), MethodHandles.publicLookup().unreflect(flat));
            } catch (IllegalAccessException | NoSuchMethodException ignored) { /* old route */ }
            coordinators.put(dispatcher, entry);
        } catch (NoSuchMethodException legacy) {
            // 旧 dispatcher 继续走旧协议。
        }
    }

    private static Method coordinator(List<Method> locals) {
        if (locals.isEmpty()) return null;
        for (Method local : locals) {
            if (!coordinators.containsKey(local.getDeclaringClass())) return null;
        }
        return coordinators.get(locals.get(0).getDeclaringClass());
    }

    /** null 表示未接管，单元素数组表示已接管（包括业务 null 和 void）。 */
    public static Object[] dispatchOutcome(Class<?> owner, String signature, Object self, Object[] args) throws Throwable {
        List<Method> locals = resolveLocalDispatches(owner == null ? null : owner.getClassLoader(), signature);
        Method coordinator = coordinator(locals);
        if (coordinator == null) {
            Object value = dispatch(owner, signature, self, args);
            return value == null ? null : new Object[]{value};
        }
        return coordinate(coordinator, locals, owner, signature, self, args);
    }

    private static Object[] coordinate(Method entry, List<Method> routes, Class<?> owner, String sig, Object self, Object[] args) throws Throwable {
        MethodHandle handle = handles.get(entry);
        if (handle != null) return (Object[]) handle.invokeExact(routes, owner, sig, self, args);
        try {
            return (Object[]) entry.invoke(null, routes, owner, sig, self, args);
        } catch (java.lang.reflect.InvocationTargetException ex) {
            throw ex.getCause();
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> Object propagate(Throwable failure) throws T { throw (T) failure; }

    /** 系统 ClassLoader 上的宿主类（由 GateBootstrapper 绑定） */
    private static volatile Object systemHost = null;

    /** 宿主的 dispatch 方法反射缓存 */
    private static volatile Method systemDispatch = null;

    /** ClassLoader → 本地 TheatreDispatcher.dispatch Method 缓存（单插件 fallback 路径） */
    private static final ConcurrentHashMap<ClassLoader, Method> localCache = new ConcurrentHashMap<ClassLoader, Method>();

    // 6.5 同一 dispatcher 可服务多个插件。用弱身份记录生命周期，不延长插件存活时间。
    private static final List<WeakReference<ClassLoader>> pluginLeases = new ArrayList<>();

    public static synchronized void setPluginLease(ClassLoader loader, boolean active) {
        if (loader == null) return;
        pluginLeases.removeIf(ref -> ref.get() == null || ref.get() == loader);
        if (active) pluginLeases.add(new WeakReference<>(loader));
    }

    public static synchronized int pluginLeaseCount() {
        pluginLeases.removeIf(ref -> ref.get() == null);
        return pluginLeases.size();
    }

    /**
     * 运行时目标签名 → 声明该目标的 dispatcher。
     *
     * 被织入类可能属于 Leaf 的服务端 URLClassLoader，也可能属于 AuraSkills 等第三方插件；
     * 它的 defining loader 与切术声明方没有必然关系，因此 loader 绝不能作为正常路由依据。
     */
    private static final ConcurrentHashMap<String, CopyOnWriteArrayList<Method>> targetRoutes =
        new ConcurrentHashMap<String, CopyOnWriteArrayList<Method>>();

    /** 多插件声明同一目标的诊断去重；真正的跨插件优先级聚合必须由 Gate 完成。 */
    private static final ConcurrentHashMap<String, Boolean> routeConflictWarnings =
        new ConcurrentHashMap<String, Boolean>();

    /**
     * JVM 进程只能由一个隔离 ClassLoader 直接拥有已加载的 JVMTI DLL。
     * Bridge 保留该 owner，并把 native 回调广播给所有插件后端，避免后加载插件再次 System.load。
     */
    private static volatile Class<?> nativeOwner;
    private static volatile Method nativeOwnerInvoke;
    private static final CopyOnWriteArrayList<Class<?>> nativeDelegates = new CopyOnWriteArrayList<Class<?>>();
    private static final ConcurrentHashMap<Class<?>, Method> nativeTransformCache = new ConcurrentHashMap<Class<?>, Method>();
    /**
     * JVMTI 回调可能在 delegate 链接辅助类时再次进入 ClassFileLoadHook；线程级闸门保证
     * 递归加载只返回原始字节，避免隔离加载器重复定义 Backend$BackendToken。
     */
    private static final ThreadLocal<Boolean> nativeTransformGuard = new ThreadLocal<Boolean>();

    /**
     * Side-car body 的字段解析缓存。
     *
     * key 与 value 都必须是弱引用语义，避免系统级 Bridge 通过 Field 反向强持有插件 ClassLoader；
     * 此处不能使用匿名 ClassValue 子类，因为 bootstrap 注入协议只复制 IncisionBridge.class，
     * 任何 IncisionBridge$1.class 都会让 canonical 类初始化失败。
     */
    private static final Map<Class<?>, WeakReference<ConcurrentHashMap<String, Object>>> accessFields =
        Collections.synchronizedMap(new WeakHashMap<Class<?>, WeakReference<ConcurrentHashMap<String, Object>>>());

    /**
     * 供 weaver 注入的 INVOKESTATIC 目标。
     *
     * <pre>
     * INVOKESTATIC io/izzel/incision/bridge/IncisionBridge.dispatch
     *   (Ljava/lang/Class;Ljava/lang/String;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;
     * </pre>
     *
     * @param targetSignature 目标方法签名（编译期常量串）
     * @param self            this 引用（静态方法时为 null）
     * @param args            原方法实参
     * @return advice 链的最终返回值；若为 null 调用方应继续执行原方法
     */
    public static Object dispatch(Class<?> ownerClass, String targetSignature, Object self, Object[] args) {
        ClassLoader definingLoader = ownerClass == null ? null : ownerClass.getClassLoader();
        List<Method> locals = resolveLocalDispatches(definingLoader, targetSignature);
        if (locals.size() == 1) {
            MethodHandle direct = handles.get(locals.get(0));
            if (direct != null) {
                try { return (Object) direct.invokeExact(targetSignature, self, args); }
                catch (Throwable failure) {
                    System.err.println("[Incision][Bridge] local dispatch failed: " + failure);
                    return null;
                }
            }
        }
        if (locals.size() > 1 && (targetSignature.endsWith("@LEAD") || targetSignature.endsWith("@TRAIL") ||
                targetSignature.endsWith("@TRAIL_THROW") || targetSignature.endsWith("@SPLICE"))) {
            Method entry = coordinator(locals);
            if (entry != null) {
                try {
                    Object[] outcome = coordinate(entry, locals, ownerClass, targetSignature, self, args);
                    return outcome == null ? null : outcome[0];
                } catch (Throwable failure) {
                    return IncisionBridge.<RuntimeException>propagate(failure);
                }
            }
        }
        if (!locals.isEmpty()) {
            Object result = null;
            boolean invoked = false;
            for (Method local : locals) {
                try {
                    Object localResult;
                    if (local.getParameterCount() == 4) {
                        localResult = local.invoke(null, targetSignature, self, args, null);
                    } else {
                        localResult = local.invoke(null, targetSignature, self, args);
                    }
                    // 未持有该 target 的 dispatcher 以 null 表示未命中，不能覆盖前一个插件的有效结果。
                    if (localResult != null) result = localResult;
                    invoked = true;
                } catch (Throwable t) {
                    System.err.println("[Incision][Bridge] local dispatch failed: " + t);
                }
            }
            if (invoked) return result;
        }
        Method m = systemDispatch;
        Object host = systemHost;
        if (m != null && host != null) {
            try {
                return m.invoke(host, targetSignature, self, args);
            } catch (Throwable t) {
                System.err.println("[Incision][Bridge] system host dispatch failed: " + t);
            }
        }
        // 精确 loader 路由失败属于生命周期错误，不能静默伪装成 advice 未命中。
        System.err.println("[Incision][Bridge] dispatch unavailable: owner=" +
            (ownerClass == null ? "null" : ownerClass.getName()) + " loader=" + definingLoader +
            " localLeases=" + localCache.size() + " targetRoutes=" + targetRoutes.size() +
            " target=" + targetSignature);
        return null;
    }

    public static Object dispatchBypass(Class<?> ownerClass, String targetSignature, Object self, Object[] args) {
        List<Method> dispatches = resolveLocalDispatches(
            ownerClass == null ? null : ownerClass.getClassLoader(), targetSignature
        );
        for (Method dispatch : dispatches) {
            Method local = resolveLocalSibling(dispatch, "dispatchBypass");
            if (local == null) continue;
            try {
                Object result = local.invoke(null, targetSignature, self, args);
                if (!isBypassMiss(result)) return result;
            } catch (Throwable t) {
                System.err.println("[Incision][Bridge] local bypass dispatch failed: " + t);
            }
        }
        return BYPASS_MISS;
    }

    public static Object bypassMiss() {
        return BYPASS_MISS;
    }

    public static boolean isBypassMiss(Object value) {
        return value == BYPASS_MISS;
    }

    /**
     * Side-car body 读取宿主私有字段的稳定入口。
     * 普通字段访问不应依赖某个插件 ClassLoader 独占的 JVMTI native image。
     */
    public static Object accessFieldGet(Object receiver, Class<?> ownerClass, String fieldName, String fieldDesc) {
        try {
            return resolveAccessField(ownerClass, fieldName, fieldDesc).get(receiver);
        } catch (Throwable t) {
            throw new IllegalStateException("Incision field read failed: " + ownerClass.getName() + "." + fieldName, t);
        }
    }

    /** Side-car body 写入宿主私有字段；访问规则与 {@link #accessFieldGet} 相同。 */
    public static void accessFieldSet(Object receiver, Class<?> ownerClass, String fieldName, String fieldDesc, Object value) {
        try {
            resolveAccessField(ownerClass, fieldName, fieldDesc).set(receiver, value);
        } catch (Throwable t) {
            throw new IllegalStateException("Incision field write failed: " + ownerClass.getName() + "." + fieldName, t);
        }
    }

    /** Side-car body 读取宿主私有静态字段。 */
    public static Object accessStaticFieldGet(Class<?> ownerClass, String fieldName, String fieldDesc) {
        return accessFieldGet(null, ownerClass, fieldName, fieldDesc);
    }

    /** Side-car body 写入宿主私有静态字段。 */
    public static void accessStaticFieldSet(Class<?> ownerClass, String fieldName, String fieldDesc, Object value) {
        accessFieldSet(null, ownerClass, fieldName, fieldDesc, value);
    }

    /**
     * Side-car body 调用宿主 private 方法（实例方法传 receiver，静态方法传 null）。
     *
     * side-car 不是宿主 nestmate，无法直接 INVOKESPECIAL/INVOKESTATIC 私有方法；这里以反射转发，
     * 原方法抛出的异常（含受检异常）原样透传，不包装为 InvocationTargetException，保持 proceed() 的异常语义。
     */
    public static Object accessInvoke(Object receiver, Class<?> ownerClass, String methodName, String methodDesc, Object[] args) {
        Method method;
        try {
            method = resolveAccessMethod(ownerClass, methodName, methodDesc);
        } catch (Throwable t) {
            throw new IllegalStateException("Incision method resolve failed: " + ownerClass.getName() + "." + methodName + methodDesc, t);
        }
        try {
            return method.invoke(receiver, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw IncisionBridge.<RuntimeException>sneakyThrow(e.getCause() != null ? e.getCause() : e);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Incision method invoke failed: " + ownerClass.getName() + "." + methodName + methodDesc, e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> T sneakyThrow(Throwable t) throws T {
        throw (T) t;
    }

    private static Method resolveAccessMethod(Class<?> ownerClass, String methodName, String methodDesc) throws NoSuchMethodException {
        String key = "()" + methodName + methodDesc;
        ConcurrentHashMap<String, Object> members = accessMembers(ownerClass);
        Object cached = members.get(key);
        if (cached instanceof Method) return (Method) cached;
        for (Method candidate : ownerClass.getDeclaredMethods()) {
            if (!candidate.getName().equals(methodName) || !methodDesc.equals(descriptorOf(candidate))) continue;
            candidate.setAccessible(true);
            Object previous = members.putIfAbsent(key, candidate);
            return previous instanceof Method ? (Method) previous : candidate;
        }
        throw new NoSuchMethodException(ownerClass.getName() + '.' + methodName + methodDesc);
    }

    private static String descriptorOf(Method method) {
        StringBuilder sb = new StringBuilder("(");
        for (Class<?> p : method.getParameterTypes()) appendDescriptor(sb, p);
        sb.append(')');
        appendDescriptor(sb, method.getReturnType());
        return sb.toString();
    }

    private static void appendDescriptor(StringBuilder sb, Class<?> type) {
        while (type.isArray()) {
            sb.append('[');
            type = type.getComponentType();
        }
        if (type == Void.TYPE) sb.append('V');
        else if (type == Integer.TYPE) sb.append('I');
        else if (type == Long.TYPE) sb.append('J');
        else if (type == Boolean.TYPE) sb.append('Z');
        else if (type == Byte.TYPE) sb.append('B');
        else if (type == Character.TYPE) sb.append('C');
        else if (type == Short.TYPE) sb.append('S');
        else if (type == Float.TYPE) sb.append('F');
        else if (type == Double.TYPE) sb.append('D');
        else sb.append('L').append(type.getName().replace('.', '/')).append(';');
    }

    /** 字段与方法共用同一张弱键缓存；方法键以 "()" 前缀区分，字段名不可能以括号开头。 */
    private static ConcurrentHashMap<String, Object> accessMembers(Class<?> ownerClass) {
        synchronized (accessFields) {
            WeakReference<ConcurrentHashMap<String, Object>> reference = accessFields.get(ownerClass);
            ConcurrentHashMap<String, Object> members = reference == null ? null : reference.get();
            if (members == null) {
                members = new ConcurrentHashMap<String, Object>();
                accessFields.put(ownerClass, new WeakReference<ConcurrentHashMap<String, Object>>(members));
            }
            return members;
        }
    }

    private static Field resolveAccessField(Class<?> ownerClass, String fieldName, String fieldDesc) throws NoSuchFieldException {
        String key = fieldName + ':' + fieldDesc;
        ConcurrentHashMap<String, Object> fields = accessMembers(ownerClass);
        Object cached = fields.get(key);
        if (cached instanceof Field) return (Field) cached;
        Class<?> cursor = ownerClass;
        while (cursor != null) {
            try {
                Field field = cursor.getDeclaredField(fieldName);
                field.setAccessible(true);
                Object previous = fields.putIfAbsent(key, field);
                return previous instanceof Field ? (Field) previous : field;
            } catch (NoSuchFieldException ignored) {
                cursor = cursor.getSuperclass();
            }
        }
        throw new NoSuchFieldException(ownerClass.getName() + '.' + fieldName + ':' + fieldDesc);
    }

    /** 宿主绑定入口 — GateBootstrapper 创建 host 后调用此方法完成注册 */
    public static synchronized void bindSystemHost(Object host) {
        systemHost = host;
        systemDispatch = resolveDispatch(host);
    }

    public static synchronized void unbindSystemHost() {
        systemHost = null;
        systemDispatch = null;
    }

    public static boolean hasSystemHost() {
        return systemHost != null && systemDispatch != null;
    }

    /** JVM 级 lease 数量；Gate holder 只能在该值归零后释放共享 delegate。 */
    public static int localLeaseCount() {
        return localCache.size();
    }

    /** 注册插件后端；返回 JVM 当前是否已有可用 native owner。 */
    public static synchronized boolean registerNativeBackend(Class<?> backendClass, boolean ownsNative) {
        if (backendClass == null) return nativeOwner != null;
        try {
            // getMethods 会解析 Backend 继承树上的所有公开签名。在 ClassFileLoadHook 激活期间，
            // 这会递归触发 Backend$BackendToken 的定义并让隔离加载器报 duplicate definition。
            // 注册阶段只解析 Bridge 协议声明本身，并在进入 native hook 前完成缓存。
            // 同时提前初始化 delegate；否则首次 Method.invoke 仍可能在 ClassFileLoadHook 内
            // 解析 Backend 继承树，把 Backend$BackendToken 的延迟定义重新带入回调递归。
            Class.forName(backendClass.getName(), true, backendClass.getClassLoader());
            Method transform = backendClass.getDeclaredMethod(
                "onSharedClassFileLoad", ClassLoader.class, String.class, byte[].class
            );
            nativeTransformCache.put(backendClass, transform);
            if (ownsNative && nativeOwner == null) {
                Method invoke = backendClass.getDeclaredMethod("sharedNativeInvoke", String.class, Object[].class);
                nativeOwnerInvoke = invoke;
                nativeOwner = backendClass;
            }
        } catch (ReflectiveOperationException e) {
            nativeTransformCache.remove(backendClass);
            throw new IllegalArgumentException("Invalid Incision native backend protocol: " + backendClass.getName(), e);
        }
        if (!nativeDelegates.contains(backendClass)) nativeDelegates.add(backendClass);
        return nativeOwner != null;
    }

    /**
     * native ClassFileLoadHook 的 JVM 级聚合入口。每个 delegate 接收前一个插件产生的字节码，
     * 因而两个插件对同一方法的织入会形成确定的先后链，而不是互相覆盖。
     */
    public static byte[] transformNative(ClassLoader loader, String name, byte[] bytes) {
        // BackendToken 是 Incision 协议接口，不是业务目标。对它进行织入会在接口定义尚未完成
        // 时重新解析同一个接口，JVM 会以 duplicate interface definition 拒绝第二次定义。
        if (name != null && (name.endsWith("/Backend$BackendToken") || name.endsWith("$BackendToken"))) {
            return null;
        }
        if (Boolean.TRUE.equals(nativeTransformGuard.get())) return null;
        nativeTransformGuard.set(Boolean.TRUE);
        byte[] current = bytes;
        boolean changed = false;
        try {
            for (Class<?> backend : nativeDelegates) {
                try {
                    Method method = nativeTransformCache.get(backend);
                    // CopyOnWrite 快照可能仍包含刚刚卸载的后端。
                    if (method == null) continue;
                    byte[] output = (byte[]) method.invoke(null, loader, name, current);
                    if (output != null) {
                        current = output;
                        changed = true;
                    }
                } catch (Throwable t) {
                    System.err.println("[Incision][Bridge] native transformer delegate failed: " + backend.getName() + " — " + t);
                }
            }
            return changed ? current : null;
        } finally {
            nativeTransformGuard.remove();
        }
    }

    /** 非 owner 插件通过这一入口复用唯一 native image。 */
    public static Object invokeNative(String operation, Object[] args) {
        if ("dispose".equals(operation)) throw new IllegalArgumentException("Release the native lease instead");
        Class<?> owner = nativeOwner;
        Method method = nativeOwnerInvoke;
        if (owner == null || method == null || method.getDeclaringClass() != owner) throw new IllegalStateException("Incision native owner unavailable");
        try {
            return method.invoke(null, operation, args);
        } catch (Throwable t) {
            throw new IllegalStateException("Incision shared native invocation failed: " + operation, t);
        }
    }

    /**
     * 插件卸载只移除自己的 delegate。最后一个 lease 才关闭 JVMTI；若 owner 先卸载，
     * 其 Class 对象必须暂留到最后一个 lease 结束，否则其他插件无法继续调用 native image。
     */
    public static synchronized void unregisterNativeBackend(Class<?> backendClass) {
        if (backendClass == null) return;
        if (!nativeDelegates.remove(backendClass)) return;
        nativeTransformCache.remove(backendClass);
        if (!nativeDelegates.isEmpty()) return;
        Class<?> owner = nativeOwner;
        Method invoke = nativeOwnerInvoke;
        nativeOwner = null;
        nativeOwnerInvoke = null;
        if (owner == null || invoke == null) return;
        try {
            invoke.invoke(null, "dispose", new Object[0]);
        } catch (Throwable t) {
            System.err.println("[Incision][Bridge] native dispose failed: " + t);
        }
    }

    // -----------------------------------------------------------------

    private static Method resolveDispatch(Object host) {
        if (host == null) return null;
        try {
            return host.getClass().getMethod(
                "dispatch", String.class, Object.class, Object[].class
            );
        } catch (Throwable t) {
            return null;
        }
    }

    private static Method resolveLocalDispatch(ClassLoader definingLoader) {
        Method cached = definingLoader == null ? null : localCache.get(definingLoader);
        if (cached != null) return cached;
        // 兼容未登记 target 的旧调用方：只有一个插件持有 lease 时路由没有歧义。
        // 多 lease 的广播由 resolveLocalDispatches 生成快照，禁止退化为“最后注册 dispatcher”。
        if (localCache.size() == 1) return localCache.values().iterator().next();
        return null;
    }

    private static List<Method> resolveLocalDispatches(ClassLoader definingLoader, String targetSignature) {
        List<Method> routed = publishedRoutes.get(baseSignature(targetSignature));
        if (routed != null) return routed;
        Method legacy = resolveLocalDispatch(definingLoader);
        if (legacy != null) return java.util.Collections.singletonList(legacy);
        // 旧版调用方不会登记 target。owner loader 又可能属于 Leaf 或第三方插件，
        // 此时广播给快照中的 dispatcher，由各自的 chain 表自行判定是否命中，禁止再因多 lease 直接断链。
        return new ArrayList<Method>(localCache.values());
    }

    /**
     * 登记目标的真实声明方。相位与 Site advice id 属于调用后缀，不参与路由键。
     */
    public static void registerLocalTarget(Class<?> dispatcherClass, String targetSignature) {
        if (dispatcherClass == null || targetSignature == null) return;
        Method dispatch = pickDispatchMethod(dispatcherClass);
        if (dispatch == null) return;
        discoverCoordinator(dispatcherClass);
        String base = baseSignature(targetSignature);
        targetRoutes.compute(base, (ignored, existing) -> {
            CopyOnWriteArrayList<Method> routes = existing != null ? existing : new CopyOnWriteArrayList<Method>();
            for (Method route : routes) {
                if (route.getDeclaringClass() == dispatcherClass) return routes;
            }
            routes.add(dispatch);
            publishedRoutes.put(base, Collections.unmodifiableList(new ArrayList<>(routes)));
            invalidatePlans();
            if (routes.size() > 1 && coordinator(routes) == null && routeConflictWarnings.putIfAbsent(base, Boolean.TRUE) == null) {
                System.err.println("[Incision][Bridge] multiple dispatchers registered for target=" + base +
                    " routes=" + routes.size() + " (cross-plugin priority requires Gate aggregation)");
            }
            return routes;
        });
    }

    /** 仅移除当前插件对指定目标的路由，不影响其他同时安装 Incision 的插件。 */
    public static void unregisterLocalTarget(ClassLoader classLoader, String targetSignature) {
        if (classLoader == null || targetSignature == null) return;
        String base = baseSignature(targetSignature);
        targetRoutes.computeIfPresent(base, (ignored, routes) -> {
            routes.removeIf(method -> method.getDeclaringClass().getClassLoader() == classLoader);
            if (routes.isEmpty()) publishedRoutes.remove(base);
            else publishedRoutes.put(base, Collections.unmodifiableList(new ArrayList<>(routes)));
            invalidatePlans();
            if (routes.size() <= 1) routeConflictWarnings.remove(base);
            return routes.isEmpty() ? null : routes;
        });
    }

    private static String baseSignature(String targetSignature) {
        int hash = targetSignature.indexOf('#');
        String withoutAdvice = hash < 0 ? targetSignature : targetSignature.substring(0, hash);
        int phase = withoutAdvice.lastIndexOf('@');
        return phase < 0 ? withoutAdvice : withoutAdvice.substring(0, phase);
    }

    /** 由 IncisionBootstrap 在 CONST 阶段调用，显式注册经过重定向后的 dispatcher 类 */
    public static void registerLocalDispatcher(Class<?> dispatcherClass) {
        if (dispatcherClass == null) return;
        Method best = pickDispatchMethod(dispatcherClass);
        if (best != null) {
            discoverCoordinator(dispatcherClass);
            localCache.put(dispatcherClass.getClassLoader(), best);
        }
    }

    /** 借鉴 MeteorInjector 的 getMethod(clazz, returnType, index) 风格 — 形状优先，名字次之 */
    private static Method pickDispatchMethod(Class<?> cls) {
        Method named3 = null, named4 = null, anyShape3 = null, anyShape4 = null;
        for (Method m : cls.getMethods()) {
            Class<?>[] pt = m.getParameterTypes();
            boolean shape3 = pt.length == 3 && pt[0] == String.class && pt[1] == Object.class && pt[2] == Object[].class;
            boolean shape4 = pt.length == 4 && pt[0] == String.class && pt[1] == Object.class && pt[2] == Object[].class;
            if (m.getName().equals("dispatch")) {
                if (shape3) named3 = m;
                else if (shape4) named4 = m;
            }
            if (anyShape3 == null && shape3) anyShape3 = m;
            if (anyShape4 == null && shape4) anyShape4 = m;
        }
        if (named4 != null) return named4;
        if (named3 != null) return named3;
        return anyShape4 != null ? anyShape4 : anyShape3;
    }

    private static Method resolveLocalSibling(Method local, String methodName) {
        if (local == null) return null;
        try {
            return local.getDeclaringClass().getMethod(methodName, String.class, Object.class, Object[].class);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 插件 DISABLE 时调用 — 移除该 ClassLoader 关联的本地 dispatcher 缓存 */
    public static void unregisterLocalDispatcher(ClassLoader cl) {
        if (cl == null) return;
        localCache.remove(cl);
        coordinators.keySet().removeIf(type -> type.getClassLoader() == cl);
        handles.keySet().removeIf(method -> method.getDeclaringClass().getClassLoader() == cl);
        for (String target : new ArrayList<String>(targetRoutes.keySet())) {
            unregisterLocalTarget(cl, target);
        }
        // 最后一个插件退出后必须断开 Gate 对首个插件 ClassLoader 的强引用；更早解绑会破坏其他 lease。
        if (localCache.isEmpty()) unbindSystemHost();
    }
}
