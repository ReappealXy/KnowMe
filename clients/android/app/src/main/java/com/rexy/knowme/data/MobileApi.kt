package com.rexy.knowme.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.rexy.knowme.Prefs
import java.security.MessageDigest
import java.time.LocalDate
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** A saved scoped grant takes precedence. Otherwise reuse the phone's original upload pair in place. */
internal class MobileApi(
    context: Context,
    private val conditional: ((String,String,String,String?) -> Wire)? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val transport: ((String,String,String,JSONObject?,Boolean) -> Pair<JSONObject?,String?>)? = null
) {
    private val ctx = context.applicationContext
    private val prefs = ctx.getSharedPreferences("mobile_access", Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(3)
    private val cache = MobileCache(ctx)
    @Volatile private var generation = 0
    private var attempt = 0
    @Volatile private var closed = false
    private class Access(val origin: String, val key: String, val life: Boolean) {
        val account: String by lazy {
            MessageDigest.getInstance("SHA-256")
                .digest("$origin\n$life\n$key".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
    }
    private var activeAccount = access()?.account

    data class Read(val data: JSONObject?, val checkedMs: Long, val cached: Boolean,
                    val refreshing: Boolean, val error: String?) {
        val denied get() = error == ACCESS_DENIED || error == DEDICATED_DENIED
    }

    data class Wire(val data: JSONObject? = null, val error: String? = null, val etag: String? = null,
                    val unchanged: Boolean = false, val denied: Boolean = false)

    private data class JobKey(val generation: Int, val epoch: Long, val account: String, val path: String)
    private class ReadJob(val entry: MobileCache.Entry?, val old: JSONObject?, val keep: Boolean, val grantVersion: Long,
                          val callbacks: MutableList<(Read) -> Unit>)
    // Accessed only from the shared disk worker, independently of slow or unavailable radios.
    private val jobs = mutableMapOf<JobKey, ReadJob>()

    private fun access(): Access? {
        val saved = prefs.all
        if ("access" in saved) {
            val key = saved["access"] as? String ?: return null
            val origin = MobileTrack.origin(saved["origin"] as? String ?: return null) ?: return null
            return if (valid(key)) Access(origin,key,key.startsWith("km_life_")) else null
        }
        // The server decides which single device can actually use the full mobile endpoints.
        return Prefs.upload(ctx)?.let { Access(it.origin,it.token,true) }
    }

    val dedicated get() = prefs.contains("access")
    val origin get() = access()?.origin ?: Prefs.getServerUrl(ctx)
    val configured get() = access() != null
    val life get() = access()?.life == true
    val scope get() = when {
        !configured -> "未连接"
        !dedicated -> "沿用手机上传码"
        life -> "生活记录"
        else -> "仅健康"
    }

    fun connect(url: String, value: String, done: (String?) -> Unit) {
        val address = requireNotNull(MobileTrack.origin(url))
        require(valid(value))
        val stamp = ++attempt
        pool.execute {
            val path = if (value.startsWith("km_life_")) "status" else "health/status"
            val (data,error) = request(Access(address,value,path=="status"),path,null,false)
            handler.post {
                if (stamp == attempt && !closed) {
                    if (data?.optBoolean("ok") == true && data.has("sync")) {
                        prefs.edit().putString("origin",address).putString("access",value).apply()
                        connectionChanged()
                        done(null)
                    } else done(error ?: "请核对服务地址与授权码")
                }
            }
        }
    }
    fun connectionChanged() {
        attempt++
        generation++
        val next = access()?.account
        if (activeAccount != next) {
            val previous = activeAccount
            activeAccount = next
            if (previous != null) disk.execute { runCatching { cache.clearAccount(previous) } }
        }
    }
    fun forget() {
        prefs.edit().remove("origin").remove("access").apply()
        connectionChanged()
    }
    fun close() {
        closed = true
        generation++
        pool.shutdownNow()
        handler.removeCallbacksAndMessages(null)
    }
    fun get(path: String, done: (JSONObject?, String?) -> Unit) = send(path, null, done)

    fun observe(path: String, force: Boolean = false, done: (Read) -> Unit) {
        if (closed) return
        val account = access()
        val problem = accessProblem(account,path,null,false)
        if (account == null || problem != null || !cacheable.matches(path)) {
            done(Read(null,0L,false,false,problem ?: "请求地址有误"))
            return
        }
        val key = JobKey(generation,cacheEpoch.get(),account.account,path)
        disk.execute {
            if (!isCurrent(key)) return@execute
            jobs[key]?.let { work ->
                work.callbacks.add(done)
                work.old?.let { deliver(key,done,Read(it,work.entry!!.checkedAt,true,true,null)) }
                return@execute
            }
            val keep = !containsRoute(path) || Prefs.allowsOfflineRoutes(ctx)
            val grant = grants[key.account]
            val entry = if (keep && grant?.problem == null) cache.read(key.account,path) else null
            val old = entry?.let { runCatching { JSONObject(it.payload) }.getOrNull() }
            val fresh = old != null && !force && now() - entry.checkedAt in 0L until maxAge(path)
            if (old != null) deliver(key,done,Read(old,entry.checkedAt,true,!fresh,null))
            if (fresh) return@execute
            val work = ReadJob(entry,old,keep,grant?.version ?: 0L,mutableListOf(done))
            jobs[key] = work
            try {
                pool.execute {
                    val tag = entry?.etag?.takeIf { old != null && wireTag.matches(it) }
                    val result = readWire(account,path,tag)
                    disk.execute { finish(key,work,result) }
                }
            } catch (_: RejectedExecutionException) {
                jobs.remove(key)
            }
        }
    }

    private fun isCurrent(key: JobKey): Boolean =
        !closed && generation == key.generation && cacheEpoch.get() == key.epoch

    private fun deliver(key: JobKey, done: (Read) -> Unit, result: Read) {
        handler.post { if (isCurrent(key)) done(result) }
    }

    private fun finish(key: JobKey, work: ReadJob, wire: Wire) {
        if (jobs[key] !== work) return
        jobs.remove(key)
        if (!isCurrent(key)) return
        val old = work.old
        val checked = now()
        fun complete(result: Read) = work.callbacks.forEach { deliver(key,it,result) }
        val state = grants[key.account]
        if (work.grantVersion != (state?.version ?: 0L)) {
            complete(Read(null,0L,false,false,state?.problem ?: ACCESS_DENIED))
            return
        }
        when {
            wire.denied -> {
                val error = wire.error ?: ACCESS_DENIED
                reject(key.account,error)
                val blocked = Read(null,0L,false,false,error)
                complete(blocked)
            }
            wire.unchanged && old != null -> {
                if (work.keep && (!containsRoute(key.path) || Prefs.allowsOfflineRoutes(ctx)))
                    cache.touch(key.account,key.path,wire.etag,checked)
                complete(Read(old,checked,false,false,null))
            }
            wire.data != null -> {
                val body = wire.data.toString()
                val same = if (body == work.entry?.payload) old else null
                if (work.keep && (!containsRoute(key.path) || Prefs.allowsOfflineRoutes(ctx)))
                    cache.put(key.account,key.path,body,wire.etag,checked)
                if (state?.problem != null) grants[key.account] = GrantState(state.version,null)
                complete(Read(same ?: wire.data,checked,false,false,null))
            }
            else -> complete(Read(old,work.entry?.checkedAt ?: 0L,old != null,false,
                wire.error ?: "未能确认服务器记录"))
        }
    }

    private fun reject(account: String, problem: String) {
        grants[account] = GrantState(nextGrantVersion.incrementAndGet(),problem)
        runCatching { cache.clearAccount(account) }
        val blocked = Read(null,0L,false,false,problem)
        for (key in jobs.keys.filter { it.account == account }) {
            jobs.remove(key)?.callbacks?.forEach { deliver(key,it,blocked) }
        }
    }

    fun clearOffline(done: (Boolean) -> Unit) {
        cacheEpoch.incrementAndGet()
        val stamp = generation
        // Queue pending work ahead of later reads so a previously started request cannot repopulate this cache.
        disk.execute {
            val ok = runCatching { cache.clear() }.isSuccess
            handler.post { if (!closed && generation == stamp) done(ok) }
        }
    }

    fun clearOfflineRoutes() {
        cacheEpoch.incrementAndGet()
        disk.execute { runCatching { cache.clearRoutes() } }
    }

    private fun readWire(account: Access, path: String, tag: String?): Wire {
        conditional?.let { return it(account.origin,account.key,path,tag) }
        transport?.let {
            val (data,error) = it(account.origin,account.key,path,null,false)
            return Wire(data,error,denied = error == ACCESS_DENIED || error == DEDICATED_DENIED)
        }
        return execute(account.origin,account.key,path,null,false,tag)
    }
    fun <T> local(work: () -> T, done: (T) -> Unit) {
        if (closed) return
        val stamp = generation
        pool.execute {
            val value = work()
            handler.post { if (!closed && stamp == generation) done(value) }
        }
    }
    fun removePlace(id: Int, done: (JSONObject?, String?) -> Unit) {
        require(id > 0)
        send("places/$id",null,done,delete=true)
    }
    fun post(path: String, body: JSONObject, done: (JSONObject?, String?) -> Unit) = send(path, body, done)
    private fun send(path: String, body: JSONObject?, done: (JSONObject?, String?) -> Unit, delete: Boolean=false) {
        if (closed) return
        val stamp = generation
        val epoch = cacheEpoch.get()
        val account = access()
        pool.execute {
            val result = request(account,path,body,delete)
            if (account != null && (result.second == ACCESS_DENIED || result.second == DEDICATED_DENIED)) {
                disk.execute { reject(account.account,result.second ?: ACCESS_DENIED) }
            } else if (account != null && body != null && path.startsWith("journal/")) {
                val saved = result.first?.takeIf { it.optString("revision").isNotBlank() }
                if (saved != null) disk.execute {
                    if (cacheEpoch.get() == epoch && grants[account.account]?.problem == null &&
                        access()?.account == account.account) {
                        val key = JobKey(stamp,epoch,account.account,path)
                        cache.put(account.account,path,saved.toString(),null,now())
                        jobs.remove(key)?.callbacks?.forEach { deliver(key,it,Read(saved,now(),false,false,null)) }
                    }
                }
            }
            handler.post { if (!closed && stamp == generation) done(result.first, result.second) }
        }
    }

    private fun accessProblem(account: Access?, path: String, body: JSONObject?, delete: Boolean): String? {
        if (account == null) return "请在设置中检查手机上传码和服务地址"
        if (!endpoint.matches(path)) return "请求地址有误"
        if (!account.life && (!path.startsWith("health/") || body != null || delete))
            return "需要生活记录授权"
        return null
    }

    private fun request(account: Access?, path: String, body: JSONObject?, delete: Boolean): Pair<JSONObject?,String?> {
        val problem = accessProblem(account,path,body,delete)
        if (account == null || problem != null) return null to problem
        transport?.let { return it(account.origin,account.key,path,body,delete) }
        val wire = execute(account.origin,account.key,path,body,delete,null)
        return wire.data to wire.error
    }

    /** Background worker only. */
    fun status(): Pair<JSONObject?,String?> {
        val account = access()
        val result = request(account,if (account?.life == true) "status" else "health/status",null,false)
        if (account != null && (result.second == ACCESS_DENIED || result.second == DEDICATED_DENIED)) {
            disk.execute { reject(account.account,result.second ?: ACCESS_DENIED) }
        }
        return result
    }

    companion object {
        private val grant = Regex("km_(life|health)_[A-Za-z0-9_-]{43}")
        private val endpoint = Regex("[a-z0-9/-]+(?:[?]days=[0-9]+)?")
        private val cacheable = Regex("(?:health/)?(?:dates|status)|(?:health/(?:trends/)?|day/|history/|trends/|journal/)[0-9]{4}-[0-9]{2}-[0-9]{2}(?:[?]days=[0-9]+)?")
        private val wireTag = Regex("(?:W/)?\"[0-9a-f]{64}\"")
        private val disk = Executors.newSingleThreadExecutor()
        private val cacheEpoch = AtomicLong()
        private val nextGrantVersion = AtomicLong()
        private data class GrantState(val version: Long, val problem: String?)
        private val grants = object : LinkedHashMap<String,GrantState>(16,.75f,true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String,GrantState>?) = size > 128
        }
        private fun containsRoute(path: String) = path == "dates" || path.startsWith("history/") || path.startsWith("day/")
        private fun maxAge(path: String): Long {
            if (path.endsWith("status")) return 60_000L
            if (path.endsWith("dates")) return 5 * 60_000L
            val date = path.substringBefore("?").substringAfterLast("/")
            return if (date == LocalDate.now().toString()) 2 * 60_000L else 30 * 60_000L
        }
        const val ACCESS_DENIED = "服务器未授权，请检查手机上传码和服务器设置"
        private const val DEDICATED_DENIED = "独立授权无效或已撤销，请检查设置"
        fun valid(value: String) = grant.matches(value)
        private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .callTimeout(25,TimeUnit.SECONDS).build()
        private const val LIMIT = 8L * 1024 * 1024
        private fun execute(url: String, key: String, path: String, body: JSONObject?, delete: Boolean, tag: String?): Wire {
            val base = MobileTrack.origin(url)
            if (base == null || (!valid(key) && !Prefs.validUpload(key))) return Wire(error="请检查服务器连接")
            return try {
                val req = Request.Builder().url("$base/api/v1/mobile/$path")
                    .header("Authorization","Bearer $key").header("Cache-Control","no-store")
                if (tag != null) req.header("If-None-Match",tag)
                if (body != null) req.post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                if (delete) req.delete()
                client.newCall(req.build()).execute().use { response ->
                    val etag = response.header("ETag")?.takeIf(wireTag::matches)
                    when (response.code) {
                        304 -> if (tag != null) Wire(etag=etag,unchanged=true) else Wire(error="服务器返回格式异常")
                        401,403 -> Wire(error=if (valid(key)) DEDICATED_DENIED else ACCESS_DENIED,denied=true)
                        409 -> Wire(error="日记已在别处修改，请重新读取并核对草稿")
                        429 -> Wire(error="请求频繁，请稍后再试")
                        404 -> Wire(error="请检查服务器版本和查询日期")
                        400,422 -> Wire(error="内容或日期不符合要求，请检查后重试")
                        200 -> {
                            val payload = response.body ?: return Wire(error="服务器未返回数据")
                            if (payload.source().request(LIMIT+1)) return Wire(error="数据过大，请缩小查询范围")
                            val json = JSONObject(payload.string())
                            if (!json.optBoolean("ok", true)) Wire(error="服务器未完成操作") else Wire(data=json,etag=etag)
                        }
                        else -> Wire(error="服务器暂不可用（${response.code}）")
                    }
                }
            } catch (_: org.json.JSONException) {
                Wire(error="服务器返回格式异常")
            } catch (_: java.io.IOException) {
                Wire(error="连接失败，请检查网络和服务器地址")
            }
        }
    }
}
