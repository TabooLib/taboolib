package taboolib.module.effect

import taboolib.common.TabooLib
import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformExecutor.PlatformTask
import taboolib.common.runtime.PluginContext
import taboolib.common.runtime.ScopedContext
import taboolib.common.util.Location
import taboolib.module.effect.math.Matrix
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 表示一个特效对象
 *
 * @author Zoyn
 */
abstract class ParticleObj(var spawner: ParticleSpawner) {

    protected val ownerCtx: PluginContext? = TabooLib.activeContextOrNull()

    open lateinit var origin: Location
    open var period = 0L

    var showType = ShowType.NONE

    @Volatile
    private var running = false
    private var matrix: Matrix? = null
    private var task: PlatformTask? = null
    private val activeTasks: MutableSet<PlatformTask> = ConcurrentHashMap.newKeySet()

    private var incrementX = 0.0
    private var incrementY = 0.0
    private var incrementZ = 0.0

    open fun getIncrementX(): Double {
        return incrementX
    }

    open fun getIncrementY(): Double {
        return incrementY
    }

    open fun getIncrementZ(): Double {
        return incrementZ
    }

    open fun setIncrementX(incrementX: Double): ParticleObj {
        this.incrementX = incrementX
        return this
    }

    open fun setIncrementY(incrementY: Double): ParticleObj {
        this.incrementY = incrementY
        return this
    }

    open fun setIncrementZ(incrementZ: Double): ParticleObj {
        this.incrementZ = incrementZ
        return this
    }

    /**
     * 得到该特效对象的矩阵
     *
     * @return [Matrix]
     */
    open fun getMatrix(): Matrix? {
        return matrix
    }

    /**
     * 给该特效对象叠加一个矩阵
     *
     * @param matrix 给定的矩阵
     * @return [ParticleObj]
     */
    open fun addMatrix(matrix: Matrix): ParticleObj {
        if (this.matrix == null) {
            setMatrix(matrix)
            return this
        }
        this.matrix = matrix.multiply(this.matrix)
        return this
    }

    /**
     * 给该特效对象设置一个矩阵
     * 该方法将会直接覆盖之前所有已经变换好的矩阵
     *
     * @param matrix 给定的矩阵
     * @return [ParticleObj]
     */
    open fun setMatrix(matrix: Matrix?): ParticleObj {
        this.matrix = matrix
        return this
    }
    /**
     * 移除该特效对象的矩阵
     * @return [ParticleObj]
     */
    open fun removeMatrix(): ParticleObj {
        matrix = null
        return this
    }

    fun hasMatrix(): Boolean {
        return matrix != null
    }

    abstract fun show()

    abstract fun calculateLocations(): List<Location>

    protected fun submitTask(
        now: Boolean = false,
        async: Boolean = false,
        delay: Long = 0L,
        period: Long = 0L,
        block: PlatformTask.() -> Unit,
    ): PlatformTask {
        val ctx = ownerCtx ?: TabooLib.activeContextOrNull()
        val taskRef = AtomicReference<PlatformTask?>()
        val completed = AtomicBoolean(false)
        val trackedBlock: PlatformTask.() -> Unit = {
            val delegate = this
            val proxy = object : PlatformTask {
                override fun cancel() {
                    completed.set(true)
                    taskRef.get()?.let { activeTasks.remove(it) }
                    delegate.cancel()
                }
            }
            try {
                block(proxy)
            } finally {
                if (period <= 0L) {
                    completed.set(true)
                    taskRef.get()?.let { activeTasks.remove(it) }
                }
            }
        }
        val wrapped: PlatformTask.() -> Unit = if (ctx != null) {
            {
                if (ctx.isClosed) {
                    completed.set(true)
                    taskRef.get()?.let { activeTasks.remove(it) }
                    cancel()
                } else {
                    ScopedContext.runWith(ctx) { trackedBlock() }
                }
            }
        } else {
            trackedBlock
        }
        val submitted = if (ctx != null) {
            submit(now = now, async = async, delay = delay, period = period, ctx = ctx, executor = wrapped)
        } else {
            submit(now = now, async = async, delay = delay, period = period, executor = wrapped)
        }
        taskRef.set(submitted)
        if (!now && !completed.get() && ctx?.isClosed != true) {
            activeTasks.add(submitted)
            if (completed.get()) {
                activeTasks.remove(submitted)
            }
        }
        return submitted
    }

    open fun alwaysShow() {
        fun start() {
            running = true
            task = submitTask(period = period) {
                if (running) {
                    show()
                }
            }
            showType = ShowType.ALWAYS_SHOW
        }

        if (running) {
            turnOffTask()
            // 此处的延迟 2tick 是为了防止turnOffTask还没把特效给关闭时的缓冲
            submitTask(delay = 2) {
                start()
            }
        } else {
            start()
        }
    }

    open fun alwaysShowAsync() {
        fun start() {
            running = true
            task = submitTask(period = period, async = true) {
                if (running) {
                    show()
                }
            }
            showType = ShowType.ALWAYS_SHOW_ASYNC
        }

        if (running) {
            turnOffTask()
            // 此处的延迟 2tick 是为了防止turnOffTask还没把特效给关闭时的缓冲
            submitTask(delay = 2) {
                start()
            }
        } else {
            start()
        }
    }

    open fun alwaysPlay() {
        val playable = this as? Playable ?: error("The effect object is unplayable")

        fun start() {
            running = true
            task = submitTask(period = period) {
                if (running) {
                    playable.playNextPoint()
                }
            }
            showType = ShowType.ALWAYS_PLAY
        }

        if (running) {
            turnOffTask()
            // 此处的延迟 2tick 是为了防止turnOffTask还没把特效给关闭时的缓冲
            submitTask(delay = 2) {
                start()
            }
        } else {
            start()
        }
    }

    open fun alwaysPlayAsync() {
        val playable = this as? Playable ?: error("The effect object is unplayable")

        fun start() {
            running = true
            task = submitTask(period = period, async = true) {
                if (running) {
                    playable.playNextPoint()
                }
            }
            showType = ShowType.ALWAYS_PLAY_ASYNC
        }

        if (running) {
            turnOffTask()
            // 此处的延迟 2tick 是为了防止turnOffTask还没把特效给关闭时的缓冲
            submitTask(delay = 2) {
                start()
            }
        } else {
            start()
        }
    }

    open fun turnOffTask() {
        running = false
        task?.let { runCatching { it.cancel() } }
        task = null
        val snapshot = activeTasks.toList()
        activeTasks.clear()
        snapshot.forEach { runCatching { it.cancel() } }
        showType = ShowType.NONE
    }

    /**
     * 通过给定一个坐标就可以使用已经指定的参数来播放粒子
     * @param location 坐标
     */
    fun spawnParticle(location: Location) {
        val showLocation = if (hasMatrix()) {
            val vector = location.clone().subtract(origin).toVector()
            val changed = matrix!!.applyVector(vector)
            origin.clone().add(changed)
        } else {
            location.clone()
        }

        // 在这里可以设置一个XYZ的变化量
        showLocation.add(incrementX, incrementY, incrementZ)

        spawner.spawn(showLocation)
    }
}