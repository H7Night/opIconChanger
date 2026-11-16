package com.opiconchanger.utils

import android.content.Context
import com.opiconchanger.model.IconAction
import com.opiconchanger.model.IconRequest
import com.opiconchanger.model.RequestAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

object IconRequestWriter {

    const val CHUNK_SIZE = IconRequest.MAX_ITEMS

    suspend fun send(context: Context, request: IconRequest): Boolean = withContext(Dispatchers.IO) {
        val requests = splitRequest(request)
        if (requests.size > 1) return@withContext writeQueue(requests)
        val json = requests.single().toJson()
        if (!IconRequest.isRequestPayloadWithinLimit(json)) {
            LogUtils.w("请求文件超过 ${IconRequest.MAX_REQUEST_BYTES}B，已拒绝写入")
            return@withContext false
        }

        try {
            val f = File(IconPaths.REQUEST_FILE)
            f.parentFile?.mkdirs()
            f.writeText(json)
            f.setReadable(true, false)
            LogUtils.i("请求文件写入成功: ${f.absolutePath} (${json.length}B)")
            return@withContext true
        } catch (e: Exception) {
            LogUtils.w("请求文件直写失败: ${e.message}")
        }

        try {
            val tmp = File(context.cacheDir, "opicon_req_tmp.json")
            tmp.writeText(json)
            tmp.setReadable(true, false)
            val r = RootExec.exec(buildFallbackCommand(tmp.absolutePath))
            if (r.succeeded) {
                LogUtils.i("su → /data/local/tmp 请求写入成功")
            } else {
                LogUtils.w("su 请求写入失败 exit=${r.exitCode}")
            }
            tmp.delete()
            r.succeeded
        } catch (e: Exception) {
            LogUtils.w("su 请求写入不可用: ${e.message}")
            false
        }
    }

    internal fun buildFallbackCommand(sourcePath: String): String =
        "cp ${RootExec.shQuote(sourcePath)} ${RootExec.shQuote(IconPaths.REQUEST_FILE_ROOT)} && " +
            "chmod 644 ${RootExec.shQuote(IconPaths.REQUEST_FILE_ROOT)}"

    internal fun fallbackRequest(action: RequestAction, failedItems: List<IconAction>): IconRequest? =
        failedItems.takeIf { it.isNotEmpty() }?.let { IconRequest(action, it) }

    internal fun splitRequest(request: IconRequest): List<IconRequest> {
        val chunks = mutableListOf<List<IconAction>>()
        var current = mutableListOf<IconAction>()
        for (item in request.items) {
            val candidate = current + item
            if (current.isNotEmpty() && !IconRequest.isRequestPayloadWithinLimit(IconRequest(request.action, candidate).toJson())) {
                chunks += current
                current = mutableListOf(item)
            } else current += item
        }
        if (current.isNotEmpty()) chunks += current
        return chunks.map { IconRequest(request.action, it) }
    }

    private fun writeQueue(requests: List<IconRequest>): Boolean = try {
        val id = UUID.randomUUID().toString().replace("-", "")
        val files = requests.mapIndexed { index, item ->
            File(IconPaths.UX_ICON_DIR, "${IconPaths.REQUEST_QUEUE_PREFIX}${id}_${index}.json")
        }
        for ((index, file) in files.withIndex()) {
            val tmp = File(file.parentFile, ".${file.name}.tmp")
            tmp.writeText(requests[index].toJson())
            if (!tmp.renameTo(file)) { tmp.delete(); throw IllegalStateException("atomic queue write failed") }
            file.setReadable(true, false)
        }
        LogUtils.i("请求队列写入成功: ${files.size} 个分片")
        true
    } catch (e: Exception) {
        LogUtils.w("请求队列写入失败: ${e.message}")
        false
    }

    internal fun chunk(items: List<IconAction>, size: Int = CHUNK_SIZE): List<List<IconAction>> =
        if (items.isEmpty()) emptyList() else items.chunked(size)
}
