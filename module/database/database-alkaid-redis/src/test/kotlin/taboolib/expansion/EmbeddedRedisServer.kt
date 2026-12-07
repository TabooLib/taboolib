package taboolib.expansion

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern

/**
 * Pure-JVM lightweight embedded RESP2 Redis server stub over ServerSocket.
 * Supports KV, TTL/PTTL, Hash, List, Set, Pub/Sub (exact & pattern), AUTH, SELECT,
 * CLIENT, HELLO (RESP2 fallback), and EVAL/EVALSHA for distributed lock & prefix scan.
 */
class EmbeddedRedisServer(
    private val expectedUser: String? = null,
    private val expectedPassword: String? = null,
) : Closeable {

    private sealed class Entry {
        @Volatile
        var expireAt: Long = -1L

        fun isExpired(now: Long = System.currentTimeMillis()): Boolean = expireAt > 0L && now >= expireAt

        class Str(var value: String) : Entry()
        class Hash(val fields: LinkedHashMap<String, String> = LinkedHashMap()) : Entry()
        class ListVal(val items: ArrayList<String> = ArrayList()) : Entry()
        class SetVal(val members: LinkedHashSet<String> = LinkedHashSet()) : Entry()
    }

    private class ClientSession(val socket: Socket, val out: OutputStream) {
        @Volatile
        var dbIndex: Int = 0
        @Volatile
        var authenticated: Boolean = false
        val channels = CopyOnWriteArraySet<String>()
        val patterns = CopyOnWriteArraySet<String>()

        fun totalSubscriptions(): Int = channels.size + patterns.size
    }

    private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val host: String = "127.0.0.1"
    val port: Int = serverSocket.localPort

    private val running = AtomicBoolean(true)
    private val storeLock = Any()
    private val dbs = ConcurrentHashMap<Int, HashMap<String, Entry>>()
    private val scriptCache = ConcurrentHashMap<String, String>()
    private val sessions = CopyOnWriteArrayList<ClientSession>()
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "embedded-redis-$port").apply { isDaemon = true }
    }

    init {
        pool.submit { acceptLoop() }
    }

    fun rawGet(key: String, db: Int = 0): String? = synchronized(storeLock) {
        val e = activeEntry(db, key)
        (e as? Entry.Str)?.value
    }

    fun keysSnapshot(db: Int = 0): Set<String> = synchronized(storeLock) {
        val map = dbMap(db)
        val now = System.currentTimeMillis()
        map.entries.removeIf { it.value.isExpired(now) }
        map.keys.toSet()
    }

    fun activeSubscriberCount(channel: String): Int = sessions.count { !it.socket.isClosed && channel in it.channels }

    fun activePatternSubscriberCount(pattern: String): Int = sessions.count { !it.socket.isClosed && pattern in it.patterns }

    fun totalActiveSubscribers(): Int = sessions.sumOf { if (!it.socket.isClosed) it.totalSubscriptions() else 0 }

    private fun dbMap(db: Int): HashMap<String, Entry> = dbs.computeIfAbsent(db) { HashMap() }

    private fun activeEntry(db: Int, key: String): Entry? {
        val map = dbMap(db)
        val entry = map[key] ?: return null
        if (entry.isExpired()) {
            map.remove(key)
            return null
        }
        return entry
    }

    private fun acceptLoop() {
        while (running.get()) {
            val socket = try {
                serverSocket.accept()
            } catch (_: SocketException) {
                break
            } catch (_: Throwable) {
                if (!running.get()) break
                continue
            }
            socket.tcpNoDelay = true
            pool.submit { handleClient(socket) }
        }
    }

    private fun handleClient(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream())
        val output = BufferedOutputStream(socket.getOutputStream())
        val session = ClientSession(socket, output)
        session.authenticated = expectedPassword == null
        sessions.add(session)
        try {
            while (running.get() && !socket.isClosed) {
                val args = readCommand(input) ?: break
                if (args.isEmpty()) continue
                val quit = executeCommand(session, args)
                if (quit) break
            }
        } catch (_: EOFException) {
            // client closed cleanly
        } catch (_: SocketException) {
            // socket closed
        } catch (_: Throwable) {
            // ignore disconnect errors during shutdown
        } finally {
            session.channels.clear()
            session.patterns.clear()
            sessions.remove(session)
            runCatching { socket.close() }
        }
    }

    private fun executeCommand(session: ClientSession, args: List<String>): Boolean {
        val cmd = args[0].uppercase()
        when (cmd) {
            "HELLO" -> {
                writeError(session, "ERR unknown command 'HELLO'")
                return false
            }
            "QUIT" -> {
                writeSimple(session, "OK")
                return true
            }
            "PING" -> {
                if (args.size > 1) writeBulk(session, args[1]) else writeSimple(session, "PONG")
                return false
            }
            "CLIENT" -> {
                writeSimple(session, "OK")
                return false
            }
            "INFO" -> {
                writeBulk(session, "# Server\r\nredis_version:6.2.0\r\n")
                return false
            }
            "AUTH" -> {
                val ok = when (args.size) {
                    2 -> expectedUser == null && (expectedPassword == null || expectedPassword == args[1])
                    3 -> (expectedUser == null || expectedUser == args[1]) && (expectedPassword == null || expectedPassword == args[2])
                    else -> false
                }
                if (ok) {
                    session.authenticated = true
                    writeSimple(session, "OK")
                } else {
                    writeError(session, "WRONGPASS invalid username-password pair")
                }
                return false
            }
            "SELECT" -> {
                if (!session.authenticated) {
                    writeError(session, "NOAUTH Authentication required.")
                    return false
                }
                session.dbIndex = args.getOrNull(1)?.toIntOrNull() ?: 0
                writeSimple(session, "OK")
                return false
            }
        }

        if (!session.authenticated) {
            writeError(session, "NOAUTH Authentication required.")
            return false
        }

        val db = session.dbIndex
        when (cmd) {
            "GET" -> {
                val key = args[1]
                val value = synchronized(storeLock) { (activeEntry(db, key) as? Entry.Str)?.value }
                writeBulk(session, value)
            }
            "SET" -> {
                val key = args[1]
                val value = args[2]
                var ttlMs = -1L
                var nx = false
                var xx = false
                var i = 3
                while (i < args.size) {
                    when (args[i].uppercase()) {
                        "EX" -> { ttlMs = args[++i].toLong() * 1000L }
                        "PX" -> { ttlMs = args[++i].toLong() }
                        "NX" -> { nx = true }
                        "XX" -> { xx = true }
                    }
                    i++
                }
                val applied = synchronized(storeLock) {
                    val exists = activeEntry(db, key) != null
                    if ((nx && exists) || (xx && !exists)) {
                        false
                    } else {
                        val entry = Entry.Str(value)
                        if (ttlMs > 0) entry.expireAt = System.currentTimeMillis() + ttlMs
                        dbMap(db)[key] = entry
                        true
                    }
                }
                if (applied) writeSimple(session, "OK") else writeBulk(session, null)
            }
            "SETNX" -> {
                val key = args[1]
                val value = args[2]
                val set = synchronized(storeLock) {
                    if (activeEntry(db, key) == null) {
                        dbMap(db)[key] = Entry.Str(value)
                        1L
                    } else 0L
                }
                writeInteger(session, set)
            }
            "SETEX" -> {
                val key = args[1]
                val sec = args[2].toLong()
                val value = args[3]
                synchronized(storeLock) {
                    val entry = Entry.Str(value)
                    if (sec > 0) entry.expireAt = System.currentTimeMillis() + sec * 1000L
                    dbMap(db)[key] = entry
                }
                writeSimple(session, "OK")
            }
            "PSETEX" -> {
                val key = args[1]
                val ms = args[2].toLong()
                val value = args[3]
                synchronized(storeLock) {
                    val entry = Entry.Str(value)
                    if (ms > 0) entry.expireAt = System.currentTimeMillis() + ms
                    dbMap(db)[key] = entry
                }
                writeSimple(session, "OK")
            }
            "DEL" -> {
                val removed = synchronized(storeLock) {
                    var count = 0L
                    for (idx in 1 until args.size) {
                        if (activeEntry(db, args[idx]) != null) {
                            dbMap(db).remove(args[idx])
                            count++
                        }
                    }
                    count
                }
                writeInteger(session, removed)
            }
            "EXISTS" -> {
                val count = synchronized(storeLock) {
                    var c = 0L
                    for (idx in 1 until args.size) {
                        if (activeEntry(db, args[idx]) != null) c++
                    }
                    c
                }
                writeInteger(session, count)
            }
            "EXPIRE" -> {
                val key = args[1]
                val sec = args[2].toLong()
                val res = synchronized(storeLock) {
                    val e = activeEntry(db, key)
                    if (e != null) {
                        if (sec <= 0) dbMap(db).remove(key) else e.expireAt = System.currentTimeMillis() + sec * 1000L
                        1L
                    } else 0L
                }
                writeInteger(session, res)
            }
            "PEXPIRE" -> {
                val key = args[1]
                val ms = args[2].toLong()
                val res = synchronized(storeLock) {
                    val e = activeEntry(db, key)
                    if (e != null) {
                        if (ms <= 0) dbMap(db).remove(key) else e.expireAt = System.currentTimeMillis() + ms
                        1L
                    } else 0L
                }
                writeInteger(session, res)
            }
            "TTL" -> {
                val res = synchronized(storeLock) {
                    val e = activeEntry(db, args[1])
                    when {
                        e == null -> -2L
                        e.expireAt < 0L -> -1L
                        else -> ((e.expireAt - System.currentTimeMillis()).coerceAtLeast(0L) + 999L) / 1000L
                    }
                }
                writeInteger(session, res)
            }
            "PTTL" -> {
                val res = synchronized(storeLock) {
                    val e = activeEntry(db, args[1])
                    when {
                        e == null -> -2L
                        e.expireAt < 0L -> -1L
                        else -> (e.expireAt - System.currentTimeMillis()).coerceAtLeast(0L)
                    }
                }
                writeInteger(session, res)
            }
            "INCR", "DECR", "INCRBY", "DECRBY" -> {
                val key = args[1]
                val delta = when (cmd) {
                    "INCR" -> 1L
                    "DECR" -> -1L
                    "INCRBY" -> args[2].toLong()
                    else -> -args[2].toLong()
                }
                val next = synchronized(storeLock) {
                    val cur = (activeEntry(db, key) as? Entry.Str)?.value?.toLong() ?: 0L
                    val v = cur + delta
                    val existing = activeEntry(db, key)
                    val entry = Entry.Str(v.toString()).apply { if (existing != null) expireAt = existing.expireAt }
                    dbMap(db)[key] = entry
                    v
                }
                writeInteger(session, next)
            }
            "INCRBYFLOAT" -> {
                val key = args[1]
                val delta = args[2].toDouble()
                val next = synchronized(storeLock) {
                    val cur = (activeEntry(db, key) as? Entry.Str)?.value?.toDouble() ?: 0.0
                    val v = cur + delta
                    dbMap(db)[key] = Entry.Str(v.toString())
                    v.toString()
                }
                writeBulk(session, next)
            }
            "KEYS" -> {
                val regex = globToRegex(args[1])
                val matches = synchronized(storeLock) {
                    val map = dbMap(db)
                    val now = System.currentTimeMillis()
                    map.entries.removeIf { it.value.isExpired(now) }
                    map.keys.filter { regex.matcher(it).matches() }
                }
                writeBulkArray(session, matches)
            }
            "TYPE" -> {
                val type = synchronized(storeLock) {
                    when (activeEntry(db, args[1])) {
                        is Entry.Str -> "string"
                        is Entry.Hash -> "hash"
                        is Entry.ListVal -> "list"
                        is Entry.SetVal -> "set"
                        null -> "none"
                    }
                }
                writeSimple(session, type)
            }
            // Hash commands
            "HSET", "HMSET" -> {
                val key = args[1]
                val added = synchronized(storeLock) {
                    val hash = (activeEntry(db, key) as? Entry.Hash) ?: Entry.Hash().also { dbMap(db)[key] = it }
                    var count = 0L
                    var i = 2
                    while (i + 1 < args.size) {
                        if (!hash.fields.containsKey(args[i])) count++
                        hash.fields[args[i]] = args[i + 1]
                        i += 2
                    }
                    count
                }
                if (cmd == "HMSET") writeSimple(session, "OK") else writeInteger(session, added)
            }
            "HGET" -> {
                val value = synchronized(storeLock) {
                    (activeEntry(db, args[1]) as? Entry.Hash)?.fields?.get(args[2])
                }
                writeBulk(session, value)
            }
            "HMGET" -> {
                val values = synchronized(storeLock) {
                    val hash = activeEntry(db, args[1]) as? Entry.Hash
                    (2 until args.size).map { hash?.fields?.get(args[it]) }
                }
                writeBulkArray(session, values)
            }
            "HDEL" -> {
                val removed = synchronized(storeLock) {
                    val hash = activeEntry(db, args[1]) as? Entry.Hash
                    var count = 0L
                    if (hash != null) {
                        for (i in 2 until args.size) {
                            if (hash.fields.remove(args[i]) != null) count++
                        }
                        if (hash.fields.isEmpty()) dbMap(db).remove(args[1])
                    }
                    count
                }
                writeInteger(session, removed)
            }
            "HGETALL" -> {
                val flat = synchronized(storeLock) {
                    val hash = activeEntry(db, args[1]) as? Entry.Hash
                    val list = ArrayList<String?>()
                    hash?.fields?.forEach { (k, v) ->
                        list.add(k)
                        list.add(v)
                    }
                    list
                }
                writeBulkArray(session, flat)
            }
            "HEXISTS" -> {
                val exists = synchronized(storeLock) {
                    if ((activeEntry(db, args[1]) as? Entry.Hash)?.fields?.containsKey(args[2]) == true) 1L else 0L
                }
                writeInteger(session, exists)
            }
            "HKEYS" -> {
                val keys = synchronized(storeLock) {
                    (activeEntry(db, args[1]) as? Entry.Hash)?.fields?.keys?.toList() ?: emptyList()
                }
                writeBulkArray(session, keys)
            }
            "HVALS" -> {
                val vals = synchronized(storeLock) {
                    (activeEntry(db, args[1]) as? Entry.Hash)?.fields?.values?.toList() ?: emptyList()
                }
                writeBulkArray(session, vals)
            }
            "HLEN" -> {
                val len = synchronized(storeLock) {
                    (activeEntry(db, args[1]) as? Entry.Hash)?.fields?.size?.toLong() ?: 0L
                }
                writeInteger(session, len)
            }
            "HINCRBY" -> {
                val next = synchronized(storeLock) {
                    val hash = (activeEntry(db, args[1]) as? Entry.Hash) ?: Entry.Hash().also { dbMap(db)[args[1]] = it }
                    val v = (hash.fields[args[2]]?.toLong() ?: 0L) + args[3].toLong()
                    hash.fields[args[2]] = v.toString()
                    v
                }
                writeInteger(session, next)
            }
            "HINCRBYFLOAT" -> {
                val next = synchronized(storeLock) {
                    val hash = (activeEntry(db, args[1]) as? Entry.Hash) ?: Entry.Hash().also { dbMap(db)[args[1]] = it }
                    val v = (hash.fields[args[2]]?.toDouble() ?: 0.0) + args[3].toDouble()
                    hash.fields[args[2]] = v.toString()
                    v.toString()
                }
                writeBulk(session, next)
            }
            // List commands
            "LPUSH", "RPUSH" -> {
                val size = synchronized(storeLock) {
                    val list = (activeEntry(db, args[1]) as? Entry.ListVal) ?: Entry.ListVal().also { dbMap(db)[args[1]] = it }
                    for (i in 2 until args.size) {
                        if (cmd == "LPUSH") list.items.add(0, args[i]) else list.items.add(args[i])
                    }
                    list.items.size.toLong()
                }
                writeInteger(session, size)
            }
            "LPOP", "RPOP" -> {
                val popped = synchronized(storeLock) {
                    val list = activeEntry(db, args[1]) as? Entry.ListVal
                    if (list == null || list.items.isEmpty()) null
                    else {
                        val item = if (cmd == "LPOP") list.items.removeAt(0) else list.items.removeAt(list.items.size - 1)
                        if (list.items.isEmpty()) dbMap(db).remove(args[1])
                        item
                    }
                }
                writeBulk(session, popped)
            }
            "LRANGE" -> {
                val slice = synchronized(storeLock) {
                    val list = (activeEntry(db, args[1]) as? Entry.ListVal)?.items ?: return@synchronized emptyList<String>()
                    val n = list.size
                    var start = args[2].toInt()
                    var stop = args[3].toInt()
                    if (start < 0) start += n
                    if (stop < 0) stop += n
                    start = start.coerceAtLeast(0)
                    stop = stop.coerceAtMost(n - 1)
                    if (start > stop || start >= n) emptyList() else list.subList(start, stop + 1).toList()
                }
                writeBulkArray(session, slice)
            }
            "LLEN" -> {
                val len = synchronized(storeLock) { (activeEntry(db, args[1]) as? Entry.ListVal)?.items?.size?.toLong() ?: 0L }
                writeInteger(session, len)
            }
            "LINDEX" -> {
                val item = synchronized(storeLock) {
                    val list = (activeEntry(db, args[1]) as? Entry.ListVal)?.items ?: return@synchronized null
                    var idx = args[2].toInt()
                    if (idx < 0) idx += list.size
                    list.getOrNull(idx)
                }
                writeBulk(session, item)
            }
            "LSET" -> {
                synchronized(storeLock) {
                    val list = (activeEntry(db, args[1]) as? Entry.ListVal)?.items
                    if (list != null) {
                        var idx = args[2].toInt()
                        if (idx < 0) idx += list.size
                        list[idx] = args[3]
                    }
                }
                writeSimple(session, "OK")
            }
            // Set commands
            "SADD" -> {
                val added = synchronized(storeLock) {
                    val set = (activeEntry(db, args[1]) as? Entry.SetVal) ?: Entry.SetVal().also { dbMap(db)[args[1]] = it }
                    var c = 0L
                    for (i in 2 until args.size) if (set.members.add(args[i])) c++
                    c
                }
                writeInteger(session, added)
            }
            "SREM" -> {
                val removed = synchronized(storeLock) {
                    val set = activeEntry(db, args[1]) as? Entry.SetVal
                    var c = 0L
                    if (set != null) {
                        for (i in 2 until args.size) if (set.members.remove(args[i])) c++
                        if (set.members.isEmpty()) dbMap(db).remove(args[1])
                    }
                    c
                }
                writeInteger(session, removed)
            }
            "SCARD" -> {
                val size = synchronized(storeLock) { (activeEntry(db, args[1]) as? Entry.SetVal)?.members?.size?.toLong() ?: 0L }
                writeInteger(session, size)
            }
            "SMEMBERS" -> {
                val members = synchronized(storeLock) { (activeEntry(db, args[1]) as? Entry.SetVal)?.members?.toList() ?: emptyList() }
                writeBulkArray(session, members)
            }
            "SISMEMBER" -> {
                val ok = synchronized(storeLock) {
                    if ((activeEntry(db, args[1]) as? Entry.SetVal)?.members?.contains(args[2]) == true) 1L else 0L
                }
                writeInteger(session, ok)
            }
            // Pub/Sub commands
            "SUBSCRIBE" -> {
                for (i in 1 until args.size) {
                    val ch = args[i]
                    session.channels.add(ch)
                    writeMixedArray(session, listOf("subscribe", ch, session.totalSubscriptions().toLong()))
                }
            }
            "UNSUBSCRIBE" -> {
                val targets = if (args.size > 1) args.subList(1, args.size) else session.channels.toList()
                if (targets.isEmpty()) {
                    writeMixedArray(session, listOf("unsubscribe", null, session.totalSubscriptions().toLong()))
                } else {
                    for (ch in targets) {
                        session.channels.remove(ch)
                        writeMixedArray(session, listOf("unsubscribe", ch, session.totalSubscriptions().toLong()))
                    }
                }
            }
            "PSUBSCRIBE" -> {
                for (i in 1 until args.size) {
                    val pat = args[i]
                    session.patterns.add(pat)
                    writeMixedArray(session, listOf("psubscribe", pat, session.totalSubscriptions().toLong()))
                }
            }
            "PUNSUBSCRIBE" -> {
                val targets = if (args.size > 1) args.subList(1, args.size) else session.patterns.toList()
                if (targets.isEmpty()) {
                    writeMixedArray(session, listOf("punsubscribe", null, session.totalSubscriptions().toLong()))
                } else {
                    for (pat in targets) {
                        session.patterns.remove(pat)
                        writeMixedArray(session, listOf("punsubscribe", pat, session.totalSubscriptions().toLong()))
                    }
                }
            }
            "PUBLISH" -> {
                val channel = args[1]
                val msg = args[2]
                var delivered = 0L
                for (sub in sessions) {
                    if (sub.socket.isClosed) continue
                    if (channel in sub.channels) {
                        runCatching {
                            writeMixedArray(sub, listOf("message", channel, msg))
                            delivered++
                        }
                    }
                    for (pat in sub.patterns) {
                        if (globToRegex(pat).matcher(channel).matches()) {
                            runCatching {
                                writeMixedArray(sub, listOf("pmessage", pat, channel, msg))
                                delivered++
                            }
                        }
                    }
                }
                writeInteger(session, delivered)
            }
            // Lua scripts used by Lock and RedisCache
            "SCRIPT" -> {
                if (args.getOrNull(1)?.equals("LOAD", true) == true) {
                    val script = args[2]
                    val sha = sha1Hex(script)
                    scriptCache[sha] = script
                    writeBulk(session, sha)
                } else {
                    writeSimple(session, "OK")
                }
            }
            "EVAL", "EVALSHA" -> {
                val script = if (cmd == "EVALSHA") {
                    scriptCache[args[1]] ?: run {
                        writeError(session, "NOSCRIPT No matching script.")
                        return false
                    }
                } else {
                    args[1]
                }
                val numKeys = args[2].toInt()
                val keys = args.subList(3, 3 + numKeys)
                val argv = args.subList(3 + numKeys, args.size)
                handleEval(session, db, script, keys, argv)
            }
            else -> {
                writeError(session, "ERR unknown command '$cmd'")
            }
        }
        return false
    }

    private fun handleEval(session: ClientSession, db: Int, script: String, keys: List<String>, argv: List<String>) {
        val lower = script.lowercase()
        when {
            // Lock.tryLock: setnx + expire
            "setnx" in lower && "expire" in lower -> {
                val res = synchronized(storeLock) {
                    val key = keys[0]
                    if (activeEntry(db, key) == null) {
                        val entry = Entry.Str(argv[0])
                        val sec = argv[1].toLong()
                        if (sec > 0) entry.expireAt = System.currentTimeMillis() + sec * 1000L
                        dbMap(db)[key] = entry
                        1L
                    } else 0L
                }
                writeInteger(session, res)
            }
            // Lock.unlock: check token == ARGV[1] then del
            "del" in lower && "get" in lower && "argv[1]" in lower -> {
                val res = synchronized(storeLock) {
                    val key = keys[0]
                    val entry = activeEntry(db, key) as? Entry.Str
                    when {
                        entry == null -> 1L
                        entry.value == argv[0] -> {
                            dbMap(db).remove(key)
                            1L
                        }
                        else -> 2L
                    }
                }
                writeInteger(session, res)
            }
            // Lock.extended: check token == ARGV[1] then expire
            "get" in lower && "expire" in lower && "argv[1]" in lower -> {
                val res = synchronized(storeLock) {
                    val key = keys[0]
                    val entry = activeEntry(db, key) as? Entry.Str
                    if (entry != null && entry.value == argv[0]) {
                        val sec = argv[1].toLong()
                        if (sec > 0) entry.expireAt = System.currentTimeMillis() + sec * 1000L
                        1L
                    } else 0L
                }
                writeInteger(session, res)
            }
            // RedisCache.delPrefix: SCAN + MATCH + DEL
            "scan" in lower && "del" in lower -> {
                val regex = globToRegex(argv[0])
                synchronized(storeLock) {
                    val map = dbMap(db)
                    val now = System.currentTimeMillis()
                    map.entries.removeIf { it.value.isExpired(now) || regex.matcher(it.key).matches() }
                }
                writeBulk(session, null)
            }
            else -> {
                writeBulk(session, "OK")
            }
        }
    }

    private fun readCommand(input: InputStream): List<String>? {
        val first = input.read()
        if (first == -1) return null
        if (first == '*'.code) {
            val count = readLine(input).toInt()
            val args = ArrayList<String>(count)
            repeat(count) {
                val marker = input.read()
                if (marker != '$'.code) throw EOFException("Expected bulk string marker")
                val len = readLine(input).toInt()
                val buf = ByteArray(len)
                var off = 0
                while (off < len) {
                    val n = input.read(buf, off, len - off)
                    if (n < 0) throw EOFException("Unexpected EOF in bulk string")
                    off += n
                }
                // consume trailing \r\n
                input.read()
                input.read()
                args.add(String(buf, StandardCharsets.UTF_8))
            }
            return args
        }
        // Inline command fallback
        val rest = readLine(input)
        val line = (first.toChar() + rest).trim()
        return if (line.isEmpty()) emptyList() else line.split(Regex("\\s+"))
    }

    private fun readLine(input: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) throw EOFException()
            if (b == '\r'.code) {
                val next = input.read()
                if (next == -1) throw EOFException()
                if (next == '\n'.code) break
                sb.append('\r').append(next.toChar())
            } else if (b == '\n'.code) {
                break
            } else {
                sb.append(b.toChar())
            }
        }
        return sb.toString()
    }

    private fun writeSimple(session: ClientSession, text: String) {
        synchronized(session.out) {
            session.out.write("+$text\r\n".toByteArray(StandardCharsets.UTF_8))
            session.out.flush()
        }
    }

    private fun writeError(session: ClientSession, text: String) {
        synchronized(session.out) {
            session.out.write("-$text\r\n".toByteArray(StandardCharsets.UTF_8))
            session.out.flush()
        }
    }

    private fun writeInteger(session: ClientSession, value: Long) {
        synchronized(session.out) {
            session.out.write(":$value\r\n".toByteArray(StandardCharsets.UTF_8))
            session.out.flush()
        }
    }

    private fun writeBulk(session: ClientSession, value: String?) {
        synchronized(session.out) {
            writeBulkUnlocked(session.out, value)
            session.out.flush()
        }
    }

    private fun writeBulkArray(session: ClientSession, items: List<String?>) {
        synchronized(session.out) {
            session.out.write("*${items.size}\r\n".toByteArray(StandardCharsets.UTF_8))
            for (item in items) {
                writeBulkUnlocked(session.out, item)
            }
            session.out.flush()
        }
    }

    private fun writeMixedArray(session: ClientSession, items: List<Any?>) {
        synchronized(session.out) {
            session.out.write("*${items.size}\r\n".toByteArray(StandardCharsets.UTF_8))
            for (item in items) {
                when (item) {
                    is Long -> session.out.write(":$item\r\n".toByteArray(StandardCharsets.UTF_8))
                    is Int -> session.out.write(":$item\r\n".toByteArray(StandardCharsets.UTF_8))
                    null -> session.out.write("$-1\r\n".toByteArray(StandardCharsets.UTF_8))
                    else -> writeBulkUnlocked(session.out, item.toString())
                }
            }
            session.out.flush()
        }
    }

    private fun writeBulkUnlocked(out: OutputStream, value: String?) {
        if (value == null) {
            out.write("$-1\r\n".toByteArray(StandardCharsets.UTF_8))
        } else {
            val bytes = value.toByteArray(StandardCharsets.UTF_8)
            out.write("$${bytes.size}\r\n".toByteArray(StandardCharsets.UTF_8))
            out.write(bytes)
            out.write("\r\n".toByteArray(StandardCharsets.UTF_8))
        }
    }

    private fun globToRegex(glob: String): Pattern {
        val sb = StringBuilder("^")
        for (ch in glob) {
            when (ch) {
                '*' -> sb.append(".*")
                '?' -> sb.append('.')
                '.', '(', ')', '[', ']', '{', '}', '+', '^', '$', '|', '\\' -> sb.append('\\').append(ch)
                else -> sb.append(ch)
            }
        }
        sb.append('$')
        return Pattern.compile(sb.toString())
    }

    private fun sha1Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(text.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket.close() }
        sessions.forEach { runCatching { it.socket.close() } }
        sessions.clear()
        pool.shutdownNow()
    }
}
