package taboolib.module.incision.runtime

import taboolib.module.incision.api.DescriptorCodec
import taboolib.module.incision.api.MethodCoordinate
import taboolib.module.incision.api.Resume
import taboolib.module.incision.api.Theatre
import taboolib.module.incision.diagnostic.Forensics
import taboolib.module.incision.diagnostic.IncisionDiagnostics
import taboolib.module.incision.diagnostic.Trauma
import taboolib.module.incision.pred.EvalContextImpl
import taboolib.module.incision.weaver.BodiesClassGenerator
import taboolib.module.incision.weaver.BridgeClassLoader
import java.util.concurrent.ConcurrentHashMap
import java.lang.reflect.Method
import java.lang.reflect.InvocationTargetException
import java.util.function.Function

/**
 * 手术现场调度器 — 接收织入字节码的回调，按 advice 链顺序触发 handler。
 *
 * 由于实际部署时调度入口是 IncisionGate（系统 ClassLoader 持有），
 * 本类是"本地实现"，会被网关在最终代理时复用 / 包装。
 */
object TheatreDispatcher {

    @JvmField
    val BYPASS_MISS: Any = CanonicalBridge.bypassMiss()

    private val registryLock = Any()
    private val chains = ConcurrentHashMap<String, AdviceChain>()
    private val wildcardEntries = ConcurrentHashMap<String, MutableList<AdviceEntry>>()

    /**
     * 存在通配描述符声明的 `owner.name` 集合，仅作 dispatch 未命中时的快速判断：
     * 不在集合内的未命中直接返回，避免热路径加锁扫描 chains。只增不减（clear 时清空），误报只多一次物化尝试。
     */
    private val patternNames: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** -Dincision.predicate.strict=true 时，谓词运行期异常上抛而非吞掉。 */
    private val predicateStrict: Boolean =
        System.getProperty("incision.predicate.strict", "false").toBoolean()

    /** 谓词异常 warn 去重表：advice id → 已 warn 标记。 */
    private val predicateWarnedIds = ConcurrentHashMap<String, Boolean>()

    private inline fun warnOnce(id: String, block: () -> Unit) {
        if (predicateWarnedIds.putIfAbsent(id, true) == null) block()
    }

    // bodies 方法缓存：按 ClassLoader 弱键隔离 + WeakReference<Method> 避免泄漏目标 ClassLoader。
    private class CachedBodyMethod(
        val methodRef: java.lang.ref.WeakReference<java.lang.reflect.Method>?,
        /** 写入时的 [BodiesBindings.version]；不一致即视为未命中。 */
        val bindingVersion: Long,
    )

    private val bodyInvokerLock = Any()
    private val bodyInvokerCache = java.util.WeakHashMap<ClassLoader, ConcurrentHashMap<String, CachedBodyMethod>>()
    private val nullLoaderBodyInvokerCache = ConcurrentHashMap<String, CachedBodyMethod>()

    private fun bodyCacheFor(loader: ClassLoader?): ConcurrentHashMap<String, CachedBodyMethod> {
        if (loader == null) return nullLoaderBodyInvokerCache
        synchronized(bodyInvokerLock) {
            return bodyInvokerCache.getOrPut(loader) { ConcurrentHashMap() }
        }
    }

    internal fun invalidateBodyCache(baseSig: String) {
        nullLoaderBodyInvokerCache.remove(baseSig)
        val maps = synchronized(bodyInvokerLock) { bodyInvokerCache.values.toList() }
        maps.forEach { it.remove(baseSig) }
    }

    /**
     * 从目标 ClassLoader 或 BridgeClassLoader 中查找 bodies 类的对应方法。
     *
     * @param baseSig 格式如 "com/example/Foo.greet(Ljava/lang/String;I)I"
     * @return bodies 类中的 static Method，或 null
     */
    fun resolveBodyInvoker(baseSig: String, targetLoader: ClassLoader?): java.lang.reflect.Method? {
        val cache = bodyCacheFor(targetLoader)
        // 先读版本再查找：若查找期间绑定变化，写回的条目版本落后，下次读取自动失效。
        val version = BodiesBindings.version
        val cached = cache[baseSig]
        if (cached != null && cached.bindingVersion == version) {
            val ref = cached.methodRef ?: return null
            ref.get()?.let { return it }
        }
        val resolved: java.lang.reflect.Method? = try {
            val parsed = parseOwnerAndMethod(baseSig)
            if (parsed == null) {
                null
            } else {
                // 当前织入代次的伴生类由 weaver 绑定；未绑定时回退旧的无代次类名。
                val bodiesClassName = BodiesBindings.lookup(targetLoader, parsed.ownerInternal, baseSig)
                    ?: BridgeClassLoader.bodiesClassName(parsed.ownerInternal)
                val bodiesClass = loadBodiesClass(bodiesClassName, targetLoader)
                if (bodiesClass != null) {
                    // 方法名必须带完整描述符，与 BodiesClassGenerator 生成规则一致，同名重载才能区分。
                    val bodyMethodName = BodiesClassGenerator.bodyMethodName(parsed.methodName, parsed.desc)
                    bodiesClass.getMethod(bodyMethodName, Any::class.java, Array<Any>::class.java)
                } else null
            }
        } catch (t: Throwable) {
            Forensics.debug("resolveBodyInvoker 未命中: $baseSig loader=${targetLoader?.javaClass?.name} — ${t.message}")
            null
        }
        cache[baseSig] = CachedBodyMethod(resolved?.let { java.lang.ref.WeakReference(it) }, version)
        return resolved
    }

    private fun loadBodiesClass(bodiesClassName: String, targetLoader: ClassLoader?): Class<*>? {
        if (targetLoader != null) {
            try {
                return Class.forName(bodiesClassName, false, targetLoader)
            } catch (_: ClassNotFoundException) {
            } catch (t: Throwable) {
                Forensics.debug("target loader bodies 加载失败: $bodiesClassName — ${t.message}")
            }
        }
        if (!BridgeClassLoader.INSTANCE.hasBodies(bodiesClassName)) return null
        return BridgeClassLoader.INSTANCE.loadClass(bodiesClassName)
    }

    /**
     * 解析宿主 owner 的 defining loader。self 可能是其他 ClassLoader 中定义的子类实例，
     * 伴生类绑定记录在 owner 的 defining loader 下，必须沿类层次找到 owner 本身。
     */
    private fun ownerLoaderOf(self: Any?, baseSig: String): ClassLoader? {
        val dot = baseSig.indexOf('.')
        // 静态目标没有 self：退回 owner 最近一次织入时绑定的 loader。
        val cls = self?.javaClass
            ?: return if (dot > 0) BodiesBindings.latestLoaderOf(baseSig.substring(0, dot)) else null
        if (dot > 0) {
            val ownerBinary = baseSig.substring(0, dot).replace('/', '.')
            var c: Class<*>? = cls
            while (c != null) {
                if (c.name == ownerBinary) return c.classLoader
                c = c.superclass
            }
        }
        return cls.classLoader
    }

    private data class ParsedSig(val ownerInternal: String, val methodName: String, val desc: String)

    /**
     * 从 baseSig 解析 owner/name/desc。
     * 格式：
     *   "com/example/Foo.greet(Ljava/lang/String;I)I"
     */
    private fun parseOwnerAndMethod(baseSig: String): ParsedSig? {
        val dotIdx = baseSig.indexOf('.')
        if (dotIdx < 0) return null
        val owner = baseSig.substring(0, dotIdx)
        val rest = baseSig.substring(dotIdx + 1)
        val parenIdx = rest.indexOf('(')
        if (parenIdx < 0) return null
        val name = rest.substring(0, parenIdx)
        val desc = rest.substring(parenIdx)
        return ParsedSig(owner, name, desc)
    }

    fun findChain(target: MethodCoordinate): AdviceChain? = chains[target.signature]

    fun chainOf(target: MethodCoordinate): AdviceChain {
        chains[target.signature]?.let { return it }
        synchronized(registryLock) {
            return chains.computeIfAbsent(target.signature) { AdviceChain(target) }
        }
    }

    fun register(entry: AdviceEntry) {
        synchronized(registryLock) {
            // owner 的 defining loader 可能属于 Leaf、AuraSkills 或其他第三方插件；按签名登记声明方才能精确回调。
            CanonicalBridge.registerTarget(TheatreDispatcher::class.java, entry.target.signature)
            val desc = entry.target.descriptor
            if (desc.contains('*')) {
                val ownerName = "${entry.target.owner}.${entry.target.name}"
                patternNames.add(ownerName)
                val wildcards = wildcardEntries.computeIfAbsent(ownerName) { java.util.concurrent.CopyOnWriteArrayList() }
                wildcards.removeIf { it.sameOwner(entry) }
                wildcards.add(entry)
                // 也在 chains 中创建通配签名对应的 chain，保证 weaver 用通配签名 LDC 时能命中
                chains.computeIfAbsent(entry.target.signature) { AdviceChain(entry.target) }.add(entry)
                for ((sig, chain) in chains) {
                    if (sig == entry.target.signature) continue
                    // 必须同时校验描述符：`m(I)*` 不能挂到 `m(Ljava/lang/String;)V` 的链上。
                    if (chain.target.owner == entry.target.owner && chain.target.name == entry.target.name &&
                        !DescriptorCodec.isPattern(chain.target.descriptor) &&
                        DescriptorCodec.matchesPattern(desc, chain.target.descriptor)
                    ) {
                        chain.add(entry)
                    }
                }
            } else {
                val chain = chains.computeIfAbsent(entry.target.signature) { AdviceChain(entry.target) }
                chain.add(entry)
                val ownerName = "${entry.target.owner}.${entry.target.name}"
                wildcardEntries[ownerName]?.forEach { w ->
                    if (DescriptorCodec.matchesPattern(w.target.descriptor, desc)) chain.add(w)
                }
            }
        }
    }

    /**
     * 为 remap 后的运行时坐标建立同一 advice 链的别名。
     *
     * Weaver 写入字节码的是运行时 owner/name/descriptor；dispatcher 若只保存 Mojang/Spigot
     * 声明坐标，会在旧版 NMS 或成员改名时路由成功却找不到 chain。
     */
    internal fun registerRuntimeAlias(runtimeTarget: MethodCoordinate, entries: List<AdviceEntry>) {
        if (entries.isEmpty()) return
        synchronized(registryLock) {
            CanonicalBridge.registerTarget(TheatreDispatcher::class.java, runtimeTarget.signature)
            val chain = chains.computeIfAbsent(runtimeTarget.signature) { AdviceChain(runtimeTarget) }
            entries.forEach(chain::add)
            // 通配运行时别名同步到已存在的具体重载链（由 weaver 物化）。
            if (DescriptorCodec.isPattern(runtimeTarget.descriptor)) {
                patternNames.add("${runtimeTarget.owner}.${runtimeTarget.name}")
                for (concrete in chains.values) {
                    if (concrete === chain || !isConcreteOverloadOf(concrete.target, runtimeTarget)) continue
                    entries.forEach(concrete::add)
                }
            }
        }
    }

    /** dispatch 未命中时的懒物化；仅当该 `owner.name` 存在通配声明时才进入加锁路径。 */
    private fun materializeOnMiss(baseSig: String): AdviceChain? {
        val paren = baseSig.indexOf('(')
        if (paren < 0 || baseSig.substring(0, paren) !in patternNames) return null
        val parsed = parseOwnerAndMethod(baseSig) ?: return null
        return materializeConcreteChain(MethodCoordinate(parsed.ownerInternal, parsed.methodName, parsed.desc))
    }

    private fun isConcreteOverloadOf(concrete: MethodCoordinate, pattern: MethodCoordinate): Boolean =
        concrete.owner == pattern.owner && concrete.name == pattern.name &&
            !DescriptorCodec.isPattern(concrete.descriptor) &&
            DescriptorCodec.matchesPattern(pattern.descriptor, concrete.descriptor)

    /**
     * 为具体重载物化 advice 链。
     *
     * 通配声明（如 `measure(*)`）命中多个重载时，weaver 为每个重载写入**具体**签名作为 dispatch key，
     * 使 proceed() 能按完整描述符找到对应的原方法体。此处把所有匹配的通配链条目汇入具体链，
     * 并登记 Bridge 路由。由 weaver 在织入时调用；dispatch 未命中时也会懒调用一次。
     *
     * @param createIfAbsent weaver 织入时为 true：即使暂无匹配条目也建立具体链与 Bridge 路由。
     *   remap 场景下通配的运行时别名在织入**之后**才由 [registerRuntimeAlias] 注册，届时会汇入已存在的具体链；
     *   若此处不预建，字节码中的具体签名只能依赖 Bridge 的兜底广播。空链在任意注销 / 按 loader 清理时回收。
     * @return 物化后的链；不存在任何匹配的 advice 且未要求创建时返回 null
     */
    internal fun materializeConcreteChain(concrete: MethodCoordinate, createIfAbsent: Boolean = false): AdviceChain? {
        if (DescriptorCodec.isPattern(concrete.descriptor)) return chains[concrete.signature]
        synchronized(registryLock) {
            val patternEntries = chains.values
                .filter { DescriptorCodec.isPattern(it.target.descriptor) && isConcreteOverloadOf(concrete, it.target) }
                .flatMap { it.list() }
            val existing = chains[concrete.signature]
            if (patternEntries.isEmpty() && !createIfAbsent) return existing
            val chain = existing ?: AdviceChain(concrete).also { chains[concrete.signature] = it }
            patternEntries.forEach(chain::add)
            CanonicalBridge.registerTarget(TheatreDispatcher::class.java, concrete.signature)
            return chain
        }
    }

    fun unregister(target: MethodCoordinate, id: String): Boolean = unregister(target, id, null)

    internal fun unregister(entry: AdviceEntry): Boolean = unregister(entry.target, entry.id, entry)

    private fun unregister(target: MethodCoordinate, id: String, expected: AdviceEntry?): Boolean {
        synchronized(registryLock) {
            var removed = false
            // 一个 entry 可能同时存在于声明坐标和 remap 后运行时坐标；按 id 清理全部投影。
            for ((signature, chain) in chains.entries.toList()) {
                removed = (if (expected == null) chain.remove(id) else chain.removeExact(expected)) || removed
                if (chain.isEmpty() && chains.remove(signature, chain)) {
                    CanonicalBridge.unregisterTarget(TheatreDispatcher::class.java.classLoader, signature)
                    invalidateBodyCache(signature)
                }
            }
            val ownerName = "${target.owner}.${target.name}"
            wildcardEntries[ownerName]?.let { entries ->
                removed = entries.removeIf { if (expected == null) it.id == id else it === expected } || removed
                if (entries.isEmpty()) wildcardEntries.remove(ownerName, entries)
            }
            predicateWarnedIds.remove(id)
            invalidateBodyCache(target.signature)
            return removed
        }
    }

    /**
     * 按插件 ClassLoader 清理所有残留 advice（含直接注册、运行时别名与通配条目），并同步回收空链、桥路由与 bodies 缓存。
     */
    fun unregisterByClassLoader(cl: ClassLoader): Int {
        IncisionDiagnostics.watchUnload(cl)
        ShareRuntime.release(cl)
        RuntimeProtocol.release(cl)
        synchronized(registryLock) {
            val removedIds = HashSet<String>()
            var removedCount = 0
            for ((signature, chain) in chains.entries.toList()) {
                val matchedIds = chain.list().filter { it.classLoader?.get() === cl }.map { it.id }
                if (matchedIds.isNotEmpty()) {
                    removedIds.addAll(matchedIds)
                    removedCount += chain.removeByClassLoader(cl)
                }
                if (chain.isEmpty() && chains.remove(signature, chain)) {
                    CanonicalBridge.unregisterTarget(TheatreDispatcher::class.java.classLoader, signature)
                    invalidateBodyCache(signature)
                }
            }
            for ((ownerName, entries) in wildcardEntries.entries.toList()) {
                entries.removeIf { e ->
                    if (e.classLoader?.get() === cl) {
                        removedIds.add(e.id)
                        true
                    } else {
                        false
                    }
                }
                if (entries.isEmpty()) wildcardEntries.remove(ownerName, entries)
            }
            for (id in removedIds) {
                predicateWarnedIds.remove(id)
            }
            synchronized(bodyInvokerLock) {
                bodyInvokerCache.remove(cl)
            }
            BodiesBindings.removeLoader(cl)
            return removedCount
        }
    }

    /**
     * 织入字节码的回调入口。返回值用作目标方法的返回值（若被覆盖）。
     *
     * @param targetSig 编译期常量字符串，格式 `owner.name(desc)return`
     * @param self      实例（静态方法时为 null）
     * @param args      原方法实参
     * @param originalInvoker 调用原方法的桥（由 weaver 注入；splice 链尾会用到）
     */
    @JvmStatic
    fun dispatch(
        targetSig: String,
        self: Any?,
        args: Array<Any?>,
        originalInvoker: ((Array<Any?>) -> Any?)? = null,
    ): Any? {
        if (taboolib.module.incision.reflex.IncisionReflex.isCurrentlySuppressed()) {
            return originalInvoker?.invoke(args)
        }
        val parsedSig = DispatchSignatureCodec.parse(targetSig)
        val baseSig = parsedSig.baseSig
        val adviceId = parsedSig.adviceId
        val phase = parsedSig.phase
        val chain = chains[baseSig] ?: materializeOnMiss(baseSig)
        if (chain == null) {
            if (adviceId != null) Forensics.warn("Site dispatch 未找到宿主 chain: target=$baseSig advice=$adviceId")
            return originalInvoker?.invoke(args)
        }
        val isThrowPhase = phase == "TRAIL_THROW"
        val entries = chain.select(adviceId, phase)
        if (entries.isEmpty()) {
            if (adviceId != null) Forensics.warn("Site dispatch 未找到 advice: target=$baseSig advice=$adviceId")
            return originalInvoker?.invoke(args)
        }

        // SPLICE 相位下若 weaver 未注入 invoker，尝试从 bodies side-car 解析
        val effectiveInvoker: ((Array<Any?>) -> Any?)? = originalInvoker ?: run {
            if (phase == "SPLICE") {
                // 确保 BridgeClassLoader 能解析目标类：用 self 的 CL 注册为 delegate
                self?.javaClass?.classLoader?.let { BridgeClassLoader.INSTANCE.registerDelegate(it) }
                val bodyMethod = resolveBodyInvoker(baseSig, ownerLoaderOf(self, baseSig))
                if (bodyMethod != null) {
                    { callArgs -> bodyMethod.invoke(null, self, callArgs) }
                } else null
            } else null
        }

        val target = chain.target
        // TRAIL_THROW 相位：args[0] 是织入期传入的 Throwable；ctx.throwable 回填
        val (ctxArgs, pendingThrow) = if (isThrowPhase) {
            val thr = args.firstOrNull() as? Throwable
            emptyArray<Any?>() to thr
        } else args to null
        val ctx = TheatreImpl(target, self, ctxArgs, entries, effectiveInvoker)
        if (phase == "LEAD" && entries.size == 1 && !IncisionDiagnostics.enabled) {
            val entry = entries[0]
            if (entry.predicate == null && entry.compiledPredicate == null && !entry.sharesInvocation) return ctx.singleLead(entry)
        }
        if (pendingThrow != null) ctx.setPendingThrowable(pendingThrow)
        return ctx.runChain()
    }

    @JvmStatic fun dispatchFlat(signature: String, self: Any?, args: Array<Any?>): Any? = dispatch(signature, self, args)

    /** 协议 V1：只导出 JDK 值和同步函数；不把本插件的 Kotlin 接口传给其他加载器。 */
    @JvmStatic
    fun exportV1(signature: String, owner: Class<*>?, self: Any?, args: Array<Any?>): Array<Any?>? {
        val parsed = DispatchSignatureCodec.parse(signature)
        val chain = chains[parsed.baseSig] ?: materializeOnMiss(parsed.baseSig) ?: return null
        val selected = chain.select(parsed.adviceId, parsed.phase, includeDisabled = true)
        val rows = selected.map { entry ->
            val call = Function<Array<Any?>, Any?> { request ->
                @Suppress("UNCHECKED_CAST")
                val control = request[1] as Function<Array<Any?>, Any?>
                if (request[0] == true && (!entry.enabled || taboolib.module.incision.reflex.IncisionReflex.isCurrentlySuppressed())) return@Function false
                @Suppress("UNCHECKED_CAST")
                val ctx = RemoteTheatre(chain.target, request[3], request[4] as Array<Any?>, control, request[5] as? Throwable)
                if (request[0] == true) {
                    val predicate = entry.compiledPredicate
                    val match = if (predicate == null) true else try {
                        predicate.test(EvalContextImpl(ctx, chain.target, { control.apply(arrayOf("result")) }))
                    } catch (e: Throwable) {
                        if (predicateStrict) throw Trauma.Predicate.RuntimeFailure(entry.predicateSource ?: "<unknown>", entry.id, e)
                        warnOnce(entry.id) { Forensics.warn("[predicate] ${entry.id}: ${e.message}") }
                        false
                    }
                    match && (entry.predicate?.invoke(ctx) ?: true)
                } else {
                    @Suppress("UNCHECKED_CAST")
                    val result = if (entry.sharesInvocation) ShareRuntime.withFrame(
                        control.apply(arrayOf("share")) as MutableMap<Any, Any>, entry.classLoader?.get()
                    ) { entry.handler(ctx) } else entry.handler(ctx)
                    if (result === Unit && entry.sourceKind != "operation") request[2] else result
                }
            }
            arrayOf(entry.id, entry.kind.name, entry.priority, entry.pluginName, entry.explicitResumeRequired,
                entry.sourceKind, entry.ordering?.before, entry.ordering?.after, call)
        }
        return arrayOf(rows, bodyFor(owner, self, parsed), Function<Array<Any?>, Method?> { input ->
            bodyFor(input[0] as? Class<*>, input[1], parsed)
        })
    }

    private fun bodyFor(owner: Class<*>?, self: Any?, parsed: DispatchSignatureCodec.Parsed): Method? {
        if (parsed.phase != "SPLICE") return null
        val loader = if (owner != null) owner.classLoader else ownerLoaderOf(self, parsed.baseSig)
        loader?.let { BridgeClassLoader.INSTANCE.registerDelegate(it) }
        return resolveBodyInvoker(parsed.baseSig, loader)
    }

    private class Combined(val entries: List<AdviceEntry>, val bodies: List<Function<Array<Any?>, Method?>>)

    /** 单核直接使用已编译快照；仅多个独立运行时才跨加载器汇入同一 Theatre。 */
    @JvmStatic
    @Suppress("UNCHECKED_CAST")
    fun coordinateV1(routes: List<Method>, owner: Class<*>?, signature: String, self: Any?, args: Array<Any?>): Array<Any?>? {
        val parsed = DispatchSignatureCodec.parse(signature)
        val local = chains[parsed.baseSig] ?: materializeOnMiss(parsed.baseSig)
        val suppressed = taboolib.module.incision.reflex.IncisionReflex.isCurrentlySuppressed()
        val entries = if (suppressed) emptyList() else local?.select(parsed.adviceId, parsed.phase, includeDisabled = routes.size > 1).orEmpty()
        var body = if (suppressed) null else bodyFor(owner, self, parsed)
        val selected = if (routes.size <= 1) entries else {
            val epoch = if (suppressed) null else CanonicalBridge.epoch()
            val cached = if (epoch == null) null else CanonicalBridge.lookupPlan(signature) as? Combined
            val plan = cached ?: run {
            val resolvers = mutableListOf<Function<Array<Any?>, Method?>>()
            val combined = ArrayList(entries)
            val target = local?.target ?: parseOwnerAndMethod(parsed.baseSig)?.let {
                MethodCoordinate(it.ownerInternal, it.methodName, it.desc)
            } ?: return null
            for (route in routes.drop(1)) {
                val exported = try {
                    route.declaringClass.getMethod("exportV1", String::class.java, Class::class.java, Any::class.java, Array<Any?>::class.java)
                        .invoke(null, signature, owner, self, args) as? Array<*> ?: continue
                } catch (e: InvocationTargetException) { throw e.targetException }
                (exported.getOrNull(2) as? Function<Array<Any?>, Method?>)?.let(resolvers::add)
                if (body == null) body = exported[1] as? Method
                for (row in exported[0] as List<Array<*>>) {
                    val call = row[8] as Function<Array<Any?>, Any?>
                    fun invoke(ctx: Theatre, test: Boolean): Any? {
                        val control = Function<Array<Any?>, Any?> { request ->
                            when (request[0]) {
                                "next" -> ctx.resume.proceed()
                                "args" -> ctx.resume.proceed(*(request[1] as Array<Any?>))
                                "result" -> (ctx as TheatreImpl).currentValue()
                                "share" -> (ctx as TheatreImpl).shareFrame()
                                "supply" -> ctx.resume.proceedResult(request[1])
                                "skip" -> ctx.resume.skip(request[1])
                                "proceeded" -> ctx.resume.proceeded
                                else -> error("Unsupported continuation")
                            }
                        }
                        return call.apply(arrayOf(test, control, Unit, ctx.self, ctx.args, ctx.throwable))
                    }
                    val entry = AdviceEntry(row[0] as String, AdviceKind.valueOf(row[1] as String), target, row[2] as Int,
                        handler = { invoke(it, false) }, predicate = { invoke(it, true) as Boolean }, pluginName = row[3] as String,
                        explicitResumeRequired = row[4] as Boolean, sourceKind = row[5] as String)
                    AdviceOrdering.declare(entry, (row[6] as? Set<String>).orEmpty(), (row[7] as? Set<String>).orEmpty())
                    combined.add(entry)
                }
            }
            Combined(AdviceOrdering.sort(combined), resolvers).also { compiled ->
                if (epoch != null && resolvers.size == routes.size - 1) CanonicalBridge.rememberPlan(signature, epoch, compiled)
            }
            }
            if (body == null && parsed.phase == "SPLICE") body = plan.bodies.firstNotNullOfOrNull { it.apply(arrayOf(owner, self)) }
            if (plan.entries.all { it.enabled }) plan.entries else plan.entries.filter { it.enabled }
        }
        if (selected.isEmpty()) return null
        val original = body
        val invoke: ((Array<Any?>) -> Any?)? = if (original == null) null else { actual ->
            try { original.invoke(null, self, actual) } catch (e: InvocationTargetException) { throw e.targetException }
        }
        val throwing = parsed.phase == "TRAIL_THROW"
        val ctx = TheatreImpl(local?.target ?: selected.first().target, self, if (throwing) emptyArray() else args, selected, invoke)
        if (throwing) (args.firstOrNull() as? Throwable)?.let(ctx::setPendingThrowable)
        val result = ctx.runChain()
        // 无可用伴生方法体且无人接管时，继续执行宿主原指令。
        return if (result == null && original == null && !ctx.hasExplicitResult()) null else arrayOf(result)
    }

    @JvmStatic
    fun dispatchBypass(targetSig: String, self: Any?, args: Array<Any?>): Any? {
        val miss = CanonicalBridge.bypassMiss()
        if (taboolib.module.incision.reflex.IncisionReflex.isCurrentlySuppressed()) {
            return miss
        }
        val parsedSig = DispatchSignatureCodec.parse(targetSig)
        val baseSig = parsedSig.baseSig
        val adviceId = parsedSig.adviceId
        val phase = parsedSig.phase
        val chain = chains[baseSig] ?: materializeOnMiss(baseSig) ?: return miss
        val entries = chain.select(adviceId, phase, bypass = true)
        if (entries.isEmpty()) return miss
        val ctx = TheatreImpl(chain.target, self, args, entries, null)
        val result = ctx.runChain()
        return if (ctx.wasIntercepted()) result else miss
    }

    fun clear() {
        CanonicalBridge.invalidatePlans()
        ShareRuntime.clear()
        synchronized(registryLock) {
            chains.clear()
            wildcardEntries.clear()
            patternNames.clear()
            predicateWarnedIds.clear()
            nullLoaderBodyInvokerCache.clear()
            synchronized(bodyInvokerLock) {
                bodyInvokerCache.clear()
            }
            BodiesBindings.clear()
        }
    }

    /** 内部 Theatre + Resume 实现 — 链式驱动 */
    private class TheatreImpl(
        override val target: MethodCoordinate,
        override val self: Any?,
        override val args: Array<Any?>,
        val entries: List<AdviceEntry>,
        val originalInvoker: ((Array<Any?>) -> Any?)?,
    ) : Theatre, Resume {

        override val resume: Resume get() = this
        override var throwable: Throwable? = null
            private set

        internal fun setPendingThrowable(t: Throwable) { throwable = t }

        private var idx = 0
        private var skipResult: Any? = null
        private var skipped = false
        private var controlCount = 0
        private var hasProceeded = false
        private var resultAvailable = false
        private var currentResult: Any? = UNSET

        override val proceeded: Boolean get() = hasProceeded

        private var frame: MutableMap<Any, Any>? = null
        internal fun shareFrame() = frame ?: ShareRuntime.frame(target.signature).also { frame = it }

        private fun invokeHandler(cur: AdviceEntry): Any? = if (cur.sharesInvocation) {
            ShareRuntime.withFrame(shareFrame(), cur.classLoader?.get()) { cur.handler(this) }
        } else cur.handler(this)

        fun singleLead(entry: AdviceEntry): Any? {
            idx = 1
            return runNode(entry)
        }

        fun runChain(): Any? {
            if (!IncisionDiagnostics.enabled) return runUntraced()
            return IncisionDiagnostics.invocation(target.signature) { runUntraced() }
        }

        private fun runUntraced(): Any? {
            // 注意：不要走 proceedInternal —— 它会预置 explicitControlUsed/hasProceeded=true，
            // 导致 handleSpliceLike 无法识别"用户在 handler 内是否调用过 proceed()"，
            // 进而对所有 @Splice 抛出 ResumeMissing。runChain 只负责进入链，不算用户显式放行。
            val result = continueChain(useExistingResult = false)
            return if (skipped) skipResult else result
        }

        /**
         * 执行 advice 上挂载的字符串编译谓词。失败：
         * - 默认：warnOnce + 视为 false。选择器错误不能扩大 advice 作用域。
         * - `-Dincision.predicate.strict=true`：抛 [Trauma.Predicate.RuntimeFailure]。
         */
        private fun evalCompiledPredicate(cur: AdviceEntry): Boolean {
            val pred = cur.compiledPredicate ?: return true
            val ctx = EvalContextImpl(this, target, resultProvider = {
                if (resultAvailable && currentResult !== UNSET) currentResult else null
            })
            return try {
                pred.test(ctx)
            } catch (t: Throwable) {
                if (predicateStrict) {
                    throw Trauma.Predicate.RuntimeFailure(cur.predicateSource ?: "<unknown>", cur.id, t)
                }
                warnOnce(cur.id) {
                    Forensics.warn(
                        "[predicate] advice=${cur.id} test 抛异常被忽略（strict=false）: ${t.message}\n" +
                                "  source: ${cur.predicateSource ?: "<unknown>"}"
                    )
                }
                false
            }
        }

        override fun proceed(): Any? = proceedInternal(args, useExistingResult = resultAvailable)

        override fun proceed(vararg args: Any?): Any? = proceedInternal(args, useExistingResult = false)

        override fun proceedResult(returnValue: Any?): Any? {
            controlCount++
            resultAvailable = true
            currentResult = returnValue
            return proceedInternal(args, useExistingResult = true)
        }

        override fun skip(returnValue: Any?): Any? {
            if (IncisionDiagnostics.enabled) IncisionDiagnostics.mark("skip")
            controlCount++
            skipResult = returnValue
            skipped = true
            return returnValue
        }

        private fun proceedInternal(callArgs: Array<out Any?>, useExistingResult: Boolean): Any? {
            if (IncisionDiagnostics.enabled) IncisionDiagnostics.mark("proceed")
            if (skipped) return skipResult
            applyArgs(callArgs)
            controlCount++
            hasProceeded = true
            return continueChain(useExistingResult)
        }

        private fun continueChain(useExistingResult: Boolean): Any? {
            if (skipped) return skipResult
            if (idx >= entries.size) {
                return finalizeLeaf(useExistingResult)
            }
            val cur = entries[idx++]
            if (!evalCompiledPredicate(cur)) {
                return continueChain(useExistingResult)
            }
            if (cur.predicate != null && !cur.predicate.invoke(this)) {
                return continueChain(useExistingResult)
            }
            return if (IncisionDiagnostics.enabled) IncisionDiagnostics.node(cur) { runNode(cur) } else runNode(cur)
        }

        private fun runNode(cur: AdviceEntry): Any? {
            return try {
                when (cur.kind) {
                    AdviceKind.LEAD -> handleLead(cur)
                    AdviceKind.TRAIL -> handleTrail(cur)
                    AdviceKind.SPLICE, AdviceKind.GRAFT, AdviceKind.BYPASS,
                    AdviceKind.TRIM, AdviceKind.EXCISE -> handleSpliceLike(cur)
                }
            } catch (t: Throwable) {
                Forensics.report(Trauma.Runtime.HandlerThrew(cur.id, target, t))
                throw t
            }
        }

        private fun handleLead(cur: AdviceEntry): Any? {
            invokeHandler(cur)
            if (skipped) return skipResult
            return continueChain(useExistingResult = resultAvailable)
        }

        private fun handleTrail(cur: AdviceEntry): Any? {
            val downstream = continueChain(useExistingResult = resultAvailable)
            if (skipped) return skipResult
            if (!resultAvailable) {
                currentResult = downstream
                resultAvailable = true
            }
            invokeHandler(cur)
            return if (skipped) skipResult else currentResolvedResult()
        }

        private fun handleSpliceLike(cur: AdviceEntry): Any? {
            val controlBefore = controlCount
            val idxBefore = idx
            val resultAvailableBefore = resultAvailable
            val currentResultBefore = currentResult
            val result = invokeHandler(cur)
            if (skipped) return skipResult
            if (cur.kind == AdviceKind.SPLICE && cur.sourceKind == "operation") {
                currentResult = result
                resultAvailable = true
                return result
            }
            if (controlCount != controlBefore || idx != idxBefore) {
                if (result != null && result !== Unit) {
                    currentResult = result
                    resultAvailable = true
                }
                return if (skipped) skipResult else currentResolvedResult()
            }
            if (result != null) {
                return skip(result)
            }
            if (cur.explicitResumeRequired) {
                throw Trauma.Runtime.ResumeMissing(cur.id, target)
            }
            resultAvailable = resultAvailableBefore
            currentResult = currentResultBefore
            return continueChain(useExistingResult = resultAvailable)
        }

        private fun finalizeLeaf(useExistingResult: Boolean): Any? {
            if (skipped) return skipResult
            if (useExistingResult && resultAvailable && currentResult !== UNSET) {
                return currentResolvedResult()
            }
            if (originalInvoker != null && IncisionDiagnostics.enabled) IncisionDiagnostics.mark("original")
            val invoked = originalInvoker?.invoke(this.args)
            currentResult = invoked
            resultAvailable = true
            return invoked
        }

        private fun currentResolvedResult(): Any? = if (resultAvailable && currentResult !== UNSET) currentResult else null

        internal fun wasIntercepted(): Boolean = skipped || controlCount > 0

        internal fun currentValue(): Any? = currentResolvedResult()

        internal fun hasExplicitResult(): Boolean = skipped || (resultAvailable && entries.any { it.sourceKind == "operation" })

        private fun applyArgs(callArgs: Array<out Any?>) {
            val limit = minOf(callArgs.size, args.size)
            for (i in 0 until limit) {
                args[i] = callArgs[i]
            }
        }

        companion object {
            private val UNSET = Any()
        }
    }
}
