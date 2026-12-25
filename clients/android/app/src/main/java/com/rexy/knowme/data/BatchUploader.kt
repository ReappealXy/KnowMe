package com.rexy.knowme.data

import android.content.Context
import android.util.Log
import com.rexy.knowme.Prefs
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.random.Random

object BatchUploader {
    private const val TAG = "KnowMeUploader"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val running = AtomicBoolean(false)
    @Volatile private var consecutiveFailures = 0
    @Volatile private var nextAllowedAttemptMs = 0L

    fun resetBackoff() {
        consecutiveFailures = 0
        nextAllowedAttemptMs = 0L
    }

    /**
     * Drain up to [maxPasses] batches synchronously on a worker thread.
     * Returns number of confirmed events delivered.
     */
    fun flushQueue(ctx: Context, forceManual: Boolean = false, maxPasses: Int = 15): Int {
        val upload = Prefs.upload(ctx)
        if (upload == null) {
            Prefs.recordSyncResult(ctx, false, "请检查 HTTPS 地址和手机上传码")
            return 0
        }
        val baseUrl = upload.origin
        val token = upload.token

        val now = System.currentTimeMillis()
        if (!forceManual && now < nextAllowedAttemptMs) {
            return 0
        }
        if (!running.compareAndSet(false, true)) {
            return 0
        }

        var totalDelivered = 0
        var batchSize = 100
        val qdb = QueueDb.get(ctx)

        try {
            for (pass in 0 until maxPasses) {
                val batch = qdb.claimOrGetNextBatch(batchSize) ?: break
                val req = Request.Builder()
                    .url("$baseUrl/api/v1/ingest/batch")
                    .header("Authorization", "Bearer $token")
                    .header("Content-Type", "application/json")
                    .post(batch.requestBodyJson.toRequestBody(JSON_MEDIA))
                    .build()

                val resp = client.newCall(req).execute()
                resp.use { r ->
                    val code = r.code
                    val respText = r.body?.string().orEmpty()
                    when {
                        code == 200 -> {
                            val obj = JSONObject(respText)
                            val ok = obj.optBoolean("ok", false)
                            val rBatchId = obj.optString("batch_id", "")
                            val inserted = obj.optInt("inserted", -1)
                            val duplicates = obj.optInt("duplicates", -1)

                            if (ok && rBatchId == batch.batchId && (inserted + duplicates) == batch.eventIds.size) {
                                qdb.confirmBatchDelivered(batch.batchId)
                                totalDelivered += batch.eventIds.size
                                consecutiveFailures = 0
                                nextAllowedAttemptMs = 0L
                                Prefs.recordSyncResult(ctx, true, "已同步 (+$totalDelivered)")
                            } else {
                                applyBackoff(ctx, "回执校验不匹配")
                                return totalDelivered
                            }
                        }
                        code == 401 || code == 403 -> {
                            // Pause uploads for 30 min on auth failure without losing local queue
                            consecutiveFailures++
                            nextAllowedAttemptMs = System.currentTimeMillis() + 30 * 60_000L
                            Prefs.recordSyncResult(ctx, false, "手机上传码验证失败 ($code)，队列已保留")
                            return totalDelivered
                        }
                        code == 413 -> {
                            // Payload too large: unseal and halve batch size
                            qdb.unsealBatchForSplit(batch.batchId)
                            batchSize = maxOf(10, batchSize / 2)
                        }
                        code == 409 || code == 422 -> {
                            Log.w(TAG, "Batch rejected ($code): $respText")
                            // If single-item batch is permanently malformed, drop just that 1 item; otherwise split to isolate
                            if (batch.eventIds.size <= 1) {
                                qdb.confirmBatchDelivered(batch.batchId)
                            } else {
                                qdb.unsealBatchForSplit(batch.batchId)
                                batchSize = 1
                            }
                        }
                        else -> {
                            val retryAfterSec = r.header("Retry-After")?.toLongOrNull()
                            applyBackoff(ctx, "HTTP $code", retryAfterSec)
                            return totalDelivered
                        }
                    }
                }
            }
            if (totalDelivered == 0 && qdb.getQueueStats().first == 0) {
                Prefs.recordSyncResult(ctx, true, "队列已清空")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Upload failed: ${e.message}")
            applyBackoff(ctx, "网络暂不可达 (${e.javaClass.simpleName})")
        } finally {
            running.set(false)
        }
        return totalDelivered
    }

    private fun applyBackoff(ctx: Context, reason: String, retryAfterSec: Long? = null) {
        consecutiveFailures++
        val baseDelaySec = retryAfterSec ?: when (consecutiveFailures) {
            1 -> 30L
            2 -> 60L
            3 -> 300L
            else -> 900L
        }
        val jitterMs = Random.nextLong(0L, 5_000L)
        nextAllowedAttemptMs = System.currentTimeMillis() + min(900L, baseDelaySec) * 1000L + jitterMs
        Prefs.recordSyncResult(ctx, false, "$reason · 稍后自动重试")
    }
}
