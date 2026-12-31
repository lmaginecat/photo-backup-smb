package com.dsh.photobak.smb

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.TreeMap

/**
 * 内存版 [SmbFs] 测试替身：URL 归一成 `share/dir/file` 键做增删改查，
 * 支持按操作注入故障、记录调用顺序、统计列目录次数。
 */
class FakeSmbFs : SmbFs {

    enum class Op {
        LIST, EXISTS, MKDIRS, DELETE, RENAME, LENGTH, CREATE_TIME,
        LAST_MODIFIED, OPEN_INPUT, OPEN_OUTPUT, SET_LAST_MODIFIED, DISK_FREE,
    }

    private class Node(
        var dir: Boolean,
        var bytes: ByteArray = ByteArray(0),
        var createTime: Long = 0L,
        var lastModified: Long = 0L,
    )

    private val lock = Any()
    private val nodes = TreeMap<String, Node>()
    private val failures = HashMap<Op, (String) -> Boolean>()
    private val renameFailures = HashMap<Op, (String, String) -> Boolean>()

    /** 每次 listFiles 的归一化路径（含根为 ""），用于断言快照/缓存只列一次目录。 */
    val listCalls = ArrayList<String>()

    /** 所有操作调用记录，形如 `LIST:photo/Camera`、`RENAME:photo/a.part->photo/a`。 */
    val calls = ArrayList<String>()

    /** 命中时 length() 返回指定值（用于模拟服务端落盘大小不符）。 */
    val lengthOverrides = HashMap<String, Long>()

    /** 命中时 delete()/rename() 静默不执行（模拟权限不足但调用不抛异常）。 */
    var ignoreDelete: (String) -> Boolean = { false }
    var ignoreRename: (String, String) -> Boolean = { _, _ -> false }

    /** diskFree() 返回值；<= 0 表示服务器不提供。 */
    var diskFreeBytes: Long = 0L

    // ---------- 测试数据构造 / 断言辅助 ----------

    fun putDir(path: String) {
        synchronized(lock) { ensureDir(path) }
    }

    fun putFile(path: String, bytes: ByteArray, lastModified: Long = 1_000L, createTime: Long = 500L) {
        synchronized(lock) {
            val clean = norm(path)
            ensureDir(clean.substringBeforeLast('/', ""))
            nodes[clean] = Node(false, bytes.copyOf(), createTime, lastModified)
        }
    }

    fun putFile(path: String, text: String, lastModified: Long = 1_000L, createTime: Long = 500L) =
        putFile(path, text.toByteArray(Charsets.UTF_8), lastModified, createTime)

    fun bytesOf(path: String): ByteArray? = synchronized(lock) { nodes[norm(path)]?.takeIf { !it.dir }?.bytes?.copyOf() }

    fun textOf(path: String): String? = bytesOf(path)?.toString(Charsets.UTF_8)

    fun has(path: String): Boolean = synchronized(lock) { nodes.containsKey(norm(path)) }

    fun lastModifiedOf(path: String): Long = synchronized(lock) { nodes[norm(path)]?.lastModified ?: -1L }

    /** 直接子项名称（文件与目录）。 */
    fun children(path: String): List<String> = synchronized(lock) {
        val p = norm(path)
        val prefix = if (p.isEmpty()) "" else "$p/"
        nodes.keys.filter { it != p && it.startsWith(prefix) && !it.removePrefix(prefix).contains('/') }
            .map { it.removePrefix(prefix) }
    }

    fun fail(op: Op, predicate: (String) -> Boolean = { true }) {
        synchronized(lock) { failures[op] = predicate }
    }

    fun failRename(predicate: (String, String) -> Boolean) {
        synchronized(lock) { renameFailures[Op.RENAME] = predicate }
    }

    // ---------- SmbFs ----------

    override fun listFiles(url: String): List<SmbFsHandle>? {
        val p = key(url)
        return synchronized(lock) {
            record("LIST", p)
            if (failed(Op.LIST, p)) throw IOException("模拟列目录失败：$p")
            if (!isDir(p)) throw IOException("不是目录：$p")
            listCalls += p
            val prefix = if (p.isEmpty()) "" else "$p/"
            nodes.keys.asSequence()
                .filter { it != p && it.startsWith(prefix) && !it.removePrefix(prefix).contains('/') }
                .map { it.removePrefix(prefix) to it }
                .map { (name, path) -> Handle(name, path) }
                .toList()
        }
    }

    override fun exists(url: String): Boolean {
        val p = key(url)
        return synchronized(lock) {
            record("EXISTS", p)
            if (failed(Op.EXISTS, p)) throw IOException("模拟探测失败：$p")
            p.isEmpty() || nodes.containsKey(p)
        }
    }

    override fun mkdirs(url: String) {
        val p = key(url)
        synchronized(lock) {
            record("MKDIRS", p)
            if (failed(Op.MKDIRS, p)) throw IOException("模拟建目录失败：$p")
            if (nodes[p]?.dir == false) throw IOException("同名文件已存在：$p")
            ensureDir(p)
        }
    }

    override fun delete(url: String) = deletePath(key(url))

    override fun rename(fromUrl: String, toUrl: String, replace: Boolean) {
        val from = key(fromUrl)
        val to = key(toUrl)
        synchronized(lock) {
            record("RENAME", "$from->$to")
            if (failed(Op.RENAME, from)) throw IOException("模拟改名失败：$from")
            if (ignoreRename(from, to)) return
            val node = nodes[from] ?: throw IOException("源不存在：$from")
            if (node.dir) throw IOException("不支持目录改名：$from")
            if (nodes.containsKey(to)) {
                if (!replace) throw IOException("目标已存在：$to")
                nodes.remove(to)
            }
            nodes.remove(from)
            ensureDir(to.substringBeforeLast('/', ""))
            nodes[to] = node
        }
    }

    override fun length(url: String): Long = lengthOf(key(url))

    override fun createTime(url: String): Long {
        val p = key(url)
        return synchronized(lock) {
            record("CREATE_TIME", p)
            if (failed(Op.CREATE_TIME, p)) throw IOException("模拟读取创建时间失败：$p")
            requireNode(p).createTime
        }
    }

    override fun lastModified(url: String): Long = lastModifiedAt(key(url))

    override fun setLastModified(url: String, time: Long) {
        val p = key(url)
        synchronized(lock) {
            record("SET_LAST_MODIFIED", p)
            if (failed(Op.SET_LAST_MODIFIED, p)) throw IOException("模拟回写时间失败：$p")
            requireNode(p).lastModified = time
        }
    }

    override fun openInput(url: String): InputStream {
        val p = key(url)
        return synchronized(lock) {
            record("OPEN_INPUT", p)
            if (failed(Op.OPEN_INPUT, p)) throw IOException("模拟读取失败：$p")
            val node = requireNode(p)
            if (node.dir) throw IOException("不能读目录：$p")
            ByteArrayInputStream(node.bytes.copyOf())
        }
    }

    override fun openOutput(url: String, append: Boolean): OutputStream {
        val p = key(url)
        return synchronized(lock) {
            record("OPEN_OUTPUT", p)
            if (failed(Op.OPEN_OUTPUT, p)) throw IOException("模拟写入失败：$p")
            if (nodes[p]?.dir == true) throw IOException("同名目录已存在：$p")
            if (!nodes.containsKey(p)) {
                ensureDir(p.substringBeforeLast('/', ""))
                nodes[p] = Node(false)
            }
            FakeOutput(p, append)
        }
    }

    override fun diskFree(url: String): Long {
        val p = key(url)
        return synchronized(lock) {
            record("DISK_FREE", p)
            if (failed(Op.DISK_FREE, p)) throw IOException("模拟查询空间失败：$p")
            diskFreeBytes
        }
    }

    // ---------- 内部 ----------

    private inner class Handle(override val name: String, private val path: String) : SmbFsHandle {
        override fun isDirectory(): Boolean = synchronized(lock) {
            requireNode(path).dir
        }

        override fun length(): Long = lengthOf(path)

        override fun createTime(): Long = synchronized(lock) {
            if (failed(Op.CREATE_TIME, path)) throw IOException("模拟读取创建时间失败：$path")
            requireNode(path).createTime
        }

        override fun lastModified(): Long = lastModifiedAt(path)

        override fun delete() = deletePath(path)
    }

    private inner class FakeOutput(private val path: String, append: Boolean) : OutputStream() {
        private val buffer = ByteArrayOutputStream()
        private var closed = false

        init {
            if (append) {
                synchronized(lock) {
                    nodes[path]?.takeIf { !it.dir }?.let { buffer.write(it.bytes) }
                }
            }
        }

        override fun write(b: Int) {
            buffer.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            buffer.write(b, off, len)
        }

        override fun close() {
            if (closed) return
            closed = true
            synchronized(lock) {
                val node = nodes[path] ?: Node(false)
                node.bytes = buffer.toByteArray()
                nodes[path] = node
            }
        }
    }

    private fun deletePath(p: String) {
        synchronized(lock) {
            record("DELETE", p)
            if (failed(Op.DELETE, p)) throw IOException("模拟删除失败：$p")
            if (ignoreDelete(p)) return
            val node = nodes[p] ?: throw IOException("删除目标不存在：$p")
            if (node.dir) {
                val prefix = "$p/"
                if (nodes.keys.any { it.startsWith(prefix) }) throw IOException("目录非空：$p")
            }
            nodes.remove(p)
        }
    }

    private fun lengthOf(p: String): Long = synchronized(lock) {
        record("LENGTH", p)
        if (failed(Op.LENGTH, p)) throw IOException("模拟读取大小失败：$p")
        lengthOverrides[p] ?: requireNode(p).let { if (it.dir) 0L else it.bytes.size.toLong() }
    }

    private fun lastModifiedAt(p: String): Long = synchronized(lock) {
        record("LAST_MODIFIED", p)
        if (failed(Op.LAST_MODIFIED, p)) throw IOException("模拟读取修改时间失败：$p")
        requireNode(p).lastModified
    }

    private fun requireNode(p: String): Node =
        nodes[p] ?: throw IOException("路径不存在：$p")

    private fun isDir(p: String): Boolean = p.isEmpty() || nodes[p]?.dir == true

    private fun ensureDir(path: String) {
        val clean = norm(path)
        if (clean.isEmpty()) return
        val parts = clean.split('/')
        var acc = ""
        for (part in parts) {
            acc = if (acc.isEmpty()) part else "$acc/$part"
            val existing = nodes[acc]
            if (existing != null && !existing.dir) throw IOException("同名文件已存在：$acc")
            if (existing == null) nodes[acc] = Node(true)
        }
    }

    private fun failed(op: Op, p: String): Boolean = failures[op]?.invoke(p) == true

    private fun record(op: String, target: String) {
        calls += "$op:$target"
    }

    /** `smb://host/share/dir/` 或 `smb://host/share/dir/file` → `share/dir[/file]`。 */
    private fun key(url: String): String {
        val afterHost = if (url.startsWith("smb://")) url.substringAfter("smb://").substringAfter('/', "") else url
        return norm(afterHost)
    }

    private fun norm(path: String): String = path.trim('/').split('/').filter { it.isNotBlank() }.joinToString("/")
}
