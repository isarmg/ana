package org.sarmg.ana

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

internal class UploadSupersededException : IllegalStateException("旧上传已被较新版本取代")

class BackupApi(
    serverUrl: String,
    private var bearerToken: String,
    client: OkHttpClient = defaultClient,
) {
    private val client = if (client === defaultClient) client else client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    private val origin = serverOrigin(serverUrl)
    internal val serverUrl = origin.toString().removeSuffix("/")
    var accountId: String = ""; private set
    var deviceId: String = ""; private set
    private val jsonType = "application/json".toMediaType()
    private val binaryType = "application/octet-stream".toMediaType()

    fun login(username: String, password: String, deviceName: String, previousDevice: String?): String {
        val printable = deviceName.codePoints().filter { !Character.isISOControl(it) }.limit(64).toArray()
        val name = String(printable, 0, printable.size).trim().ifBlank { "Android" }
        val body = JSONObject()
            .put("username", username)
            .put("password", password)
            .put("device_name", name)
            .put("platform", "android")
            .apply { previousDevice?.let { put("device_id", it) } }
            .toString()
            .toRequestBody(jsonType)
        val request = Request.Builder().url("$serverUrl/v1/auth/login").post(body).build()
        val response = client.newCall(request).execute()
        response.use {
            val text = it.body.string()
            if (it.code == 401 || it.code == 403) error("用户名或密码错误，或账户已停用")
            if (it.code == 409) error("设备登录受限，请联系管理员检查设备状态和数量")
            if (!it.isSuccessful) error("登录失败（HTTP ${it.code}），请稍后重试")
            val result = JSONObject(text)
            val token = result.getString("bearer_token")
            check(token.isNotBlank()) { "服务器没有返回有效登录凭据" }
            accountId = result.getString("account_id"); deviceId = result.getString("device_id")
            bearerToken = token
            return token
        }
    }

    fun revokeSession() {
        val request = authenticated(Request.Builder().url("$serverUrl/v1/auth/logout"))
            .post(ByteArray(0).toRequestBody()).build()
        val call = client.newCall(request)
        call.timeout().timeout(4, TimeUnit.SECONDS)
        call.execute().close()
    }

    fun createUpload(requestJson: String, generationId: String, operationHeader: String): JSONObject =
        jsonRequest("$serverUrl/v1/uploads", "POST", requestJson, uploadOperation = operationHeader to generationId)

    fun uploadPart(uploadId: String, index: Int, file: File, onBytesSent: (Long) -> Unit = {}) {
        val request = authenticated(Request.Builder().url("$serverUrl/v1/uploads/$uploadId/parts/$index"))
            .put(ByteProgressRequestBody(file.asRequestBody(binaryType), onBytesSent))
            .build()
        client.newCall(request).execute().use {
            requireSuccess(it, if (it.isSuccessful) "" else it.body.string())
        }
    }

    fun complete(uploadId: String): JSONObject =
        jsonRequest("$serverUrl/v1/uploads/$uploadId/complete", "POST", "{}")

    fun syncAlbum(
        sourceAlbumId: String,
        name: String,
        sourceAssetIds: Set<String>,
        replaceMembers: Boolean,
    ): JSONObject {
        return AlbumSyncBatch.send(sourceAlbumId, name, sourceAssetIds, replaceMembers) { body ->
            jsonRequest("$serverUrl/v1/albums", "POST", body)
        }
    }

    fun timeline(cursor: String? = null, trashed: Boolean = false, favorite: Boolean = false, albumId: String? = null, filters: CloudFilters = CloudFilters()): JSONObject {
        val suffix = buildString {
            append("?limit=100&trashed=").append(trashed)
            filters.params().forEach { (name, value) -> append("&").append(name).append("=").append(java.net.URLEncoder.encode(value, "UTF-8")) }
            if (favorite) append("&favorite=true")
            if (albumId != null) append("&album_id=").append(java.net.URLEncoder.encode(albumId, "UTF-8"))
            if (!cursor.isNullOrBlank()) append("&cursor=").append(java.net.URLEncoder.encode(cursor, "UTF-8"))
        }
        return jsonRequest("$serverUrl/v1/timeline$suffix", "GET", null)
    }

    internal fun get(path: String): JSONObject {
        client.newCall(authenticated(Request.Builder().url(resolve(path))).get().build()).execute().use {
            check(it.isSuccessful) { "图库请求失败：${it.code}" }
            return JSONObject(it.body.string())
        }
    }
    internal fun devices() = jsonArrayRequest("$serverUrl/v1/devices")

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    internal fun videoFactory(resource: RemoteResource): androidx.media3.datasource.DataSource.Factory {
        val headers = mapOf("Authorization" to "Bearer $bearerToken")
        val mediaClient = client.newBuilder().addNetworkInterceptor { chain ->
            val request = chain.request()
            val response = chain.proceed(if (request.header("Range") == null) request else {
                request.newBuilder().header("If-Range", resource.originalETag).build()
            })
            if (response.isSuccessful && !resource.acceptsETag(response.header("ETag"), preview = false)) {
                response.close()
                throw java.io.IOException("云端资源已更新，请刷新图库后重试")
            }
            response
        }.build()
        return androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(mediaClient).setDefaultRequestProperties(headers)
    }

    fun manifest(resourceId: String): JSONObject = jsonRequest("$serverUrl/v1/resources/$resourceId", "GET", null)

    fun sync(after: Long): JSONObject =
        jsonRequest("$serverUrl/v1/sync?after=$after&limit=1000&include_assets=true", "GET", null)

    fun updateAsset(assetId: String, favorite: Boolean? = null, archived: Boolean? = null): JSONObject {
        val body = JSONObject()
        favorite?.let { body.put("favorite", it) }
        archived?.let { body.put("archived", it) }
        return jsonRequest("$serverUrl/v1/assets/$assetId", "PATCH", body.toString())
    }

    fun trashAsset(assetId: String) {
        jsonRequest("$serverUrl/v1/assets/$assetId/trash", "POST", "{}", expectJson = false)
    }

    fun restoreAsset(assetId: String) {
        jsonRequest("$serverUrl/v1/assets/$assetId/restore", "POST", "{}", expectJson = false)
    }

    fun deleteAssetPermanently(assetId: String) {
        jsonRequest("$serverUrl/v1/assets/$assetId", "DELETE", "{}", expectJson = false)
    }

    fun duplicateGroups(): JSONArray =
        jsonArrayRequest("$serverUrl/v1/duplicates?limit=50")

    fun listAlbums(): JSONArray = jsonArrayRequest("$serverUrl/v1/albums")

    fun listTags(): JSONArray = jsonArrayRequest("$serverUrl/v1/tags")

    fun createTag(name: String): JSONObject = jsonRequest(
        "$serverUrl/v1/tags",
        "POST",
        JSONObject().put("name", name).toString(),
    )

    fun addTag(asset: RemoteAsset, rawName: String) {
        val name = rawName.trim()
        if (name.isEmpty()) return
        check(name in asset.tagNames || asset.tagNames.size < RemoteAsset.MAX_TAGS) { "每项媒体最多添加16个标签，请先移除一个标签" }
        val tag = resolveTag(name)
        addTagAsset(tag.getString("tag_id"), asset.id)
    }

    fun addTagAsset(tagId: String, assetId: String) {
        jsonRequest("$serverUrl/v1/tags/$tagId/assets/$assetId", "POST", "{}", expectJson = false)
    }

    fun removeTagAsset(tagId: String, assetId: String) {
        jsonRequest("$serverUrl/v1/tags/$tagId/assets/$assetId", "DELETE", "{}", expectJson = false)
    }

    internal suspend fun downloadCancellable(resource: RemoteResource, output: OutputStream, preview: Boolean = false): Unit = suspendCancellableCoroutine { continuation ->
        val path = if (preview) "/v1/resources/${resource.id}/preview" else resource.contentPath
        val request = authenticated(Request.Builder().url(resolve(path))).get().build()
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }
            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                try {
                    response.use {
                        check(it.isSuccessful) { "下载失败：${it.code}" }
                        check(resource.acceptsETag(it.header("ETag"), preview)) { "云端资源已更新，请刷新图库后重试" }
                        it.body.byteStream().use { input -> input.copyTo(output) }
                    }
                    if (continuation.isActive) continuation.resume(Unit)
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
        })
    }

    private fun requireSuccess(response: okhttp3.Response, text: String) {
        if (response.isSuccessful) return
        val failure = UploadHttpFailure.parse(response.code, text, response.header("Retry-After"))
        if (response.code == 409 && failure.code == "upload_superseded") throw UploadSupersededException()
        throw failure
    }

    fun resolveTag(name: String): JSONObject {
        val tags = listTags()
        for (index in 0 until tags.length()) {
            val tag = tags.getJSONObject(index)
            if (tag.getString("name") == name) return tag
        }
        // Server creation is idempotent for the account/name, including races.
        return createTag(name)
    }

    private fun jsonRequest(url: String, method: String, bodyText: String?, expectJson: Boolean = true, uploadOperation: Pair<String, String>? = null): JSONObject {
        val builder = authenticated(Request.Builder().url(url))
        uploadOperation?.let { (name, generation) -> builder.header(name, generation) }
        builder.method(method, if (method == "GET") null else (bodyText ?: "{}").toRequestBody(jsonType))
        val text = checkedResponseText(builder.build(), expectJson)
        return if (text.isNotBlank()) JSONObject(text) else JSONObject()
    }

    private fun jsonArrayRequest(url: String): JSONArray {
        val request = authenticated(Request.Builder().url(url)).get().build()
        return JSONArray(checkedResponseText(request))
    }

    private fun checkedResponseText(request: Request, readSuccessfulBody: Boolean = true): String {
        return client.newCall(request).execute().use { response ->
            val text = if (readSuccessfulBody || !response.isSuccessful) response.body.string() else ""
            requireSuccess(response, text)
            text
        }
    }

    internal fun resolve(path: String): String {
        val url = origin.resolve(path) ?: error("资源地址无效")
        require(url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port &&
            url.username.isEmpty() && url.password.isEmpty()) { "资源地址必须与配置的服务器同源" }
        return url.toString()
    }

    private fun authenticated(builder: Request.Builder): Request.Builder =
        builder.header("Authorization", "Bearer $bearerToken")

    companion object {
        internal fun serverOrigin(address: String): okhttp3.HttpUrl {
            val input = address.trim()
            val origin = input.toHttpUrlOrNull()
            require(origin != null && input.startsWith("${origin.scheme}://", ignoreCase = true) &&
                origin.username.isEmpty() && origin.password.isEmpty() &&
                origin.encodedPath == "/" && origin.query == null && origin.fragment == null) {
                "请输入 HTTP 或 HTTPS 服务器根地址，例如 https://backup.example.com"
            }
            return origin
        }

        private val defaultClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.MINUTES)
            .writeTimeout(10, TimeUnit.MINUTES)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
