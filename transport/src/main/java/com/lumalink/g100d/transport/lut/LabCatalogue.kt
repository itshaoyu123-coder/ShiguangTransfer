package com.lumalink.g100d.transport.lut

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.AtomicFile
import com.lumalink.g100d.core.diagnostics.Diagnostics
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONArray

internal data class LabLut(val id: String, val title: String, val author: String, val imagePath: String)
internal data class LabDetail(val overview: String, val photoStyle: String, val hasGrid33: Boolean)
internal class LabConnectionException(message: String, cause: Throwable? = null) : IOException(message, cause)

internal class LabCatalogue(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val cache = AtomicFile(File(context.cacheDir, "official-lut-catalogue.json"))
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    fun list(onPage: (List<LabLut>) -> Unit): List<LabLut> {
        val items = linkedMapOf<String, LabLut>()
        var offset = 0
        while (offset < 1024) {
            val query = languageBody().put("offset", offset.toString()).put("limit", "48")
                .put("order", JSONObject().put("key", "created").put("order", "desc"))
            val entries = json("luts/filter", query).getJSONArray("filter")
            val count = entries.length()
            if (count == 0) break
            val before = items.size
            for (index in 0 until count) {
                val entry = entries.getJSONObject(index)
                val id = entry.getString("code")
                items[id] = LabLut(
                    id,
                    entry.getString("title"),
                    entry.optJSONObject("creator")?.optString("name").orEmpty(),
                    entry.optJSONObject("thumbnail")?.optString("path").orEmpty(),
                )
            }
            onPage(items.values.toList())
            if (before == items.size) break
            offset += count
        }
        return items.values.toList().also { if (it.isNotEmpty()) storeCache(it) }
    }

    fun loadCached(): List<LabLut> = synchronized(cache) {
        try {
            val bytes = cache.openRead().use { readBounded(it, 2 * 1024 * 1024) }
            val array = JSONArray(bytes.decodeToString())
            List(array.length()) { index ->
                val entry = array.getJSONObject(index)
                LabLut(entry.getString("id"), entry.getString("title"), entry.getString("author"), entry.getString("image"))
            }
        } catch (_: IOException) {
            emptyList()
        } catch (_: JSONException) {
            emptyList()
        }
    }

    private fun storeCache(items: List<LabLut>) = synchronized(cache) {
        val array = JSONArray()
        for (entry in items) {
            array.put(JSONObject().put("id", entry.id).put("title", entry.title)
                .put("author", entry.author).put("image", entry.imagePath))
        }
        val output = try {
            cache.startWrite()
        } catch (_: IOException) {
            return@synchronized
        }
        try {
            output.write(array.toString().encodeToByteArray())
            cache.finishWrite(output)
        } catch (_: IOException) {
            cache.failWrite(output)
        }
    }

    fun detail(id: String): LabDetail {
        val data = json("lut", languageBody().put("code", id))
        if (data.optString("code") != id) throw IOException("Unexpected LUT ID")
        val file = data.optJSONObject("file")
        return LabDetail(data.optString("overview"), data.optString("photo_style"),
            file != null && !file.isNull("grid33") && file.optString("grid33").isNotBlank())
    }

    fun download(id: String): ByteArray {
        val request = request("luts/download", JSONObject().put("code", id).put("key", "grid33"), "application/zip")
        val archive = execute(request, CubeLutValidator.MAX_BYTES)
        return ZipInputStream(archive.inputStream()).use { zip ->
            val entry = zip.nextEntry ?: throw IOException("Empty LUT package")
            if (entry.isDirectory || !entry.name.endsWith(".cube", ignoreCase = true)) {
                throw IOException("Missing CUBE")
            }
            val cube = readBounded(zip, CubeLutValidator.MAX_BYTES)
            if (zip.nextEntry != null) throw IOException("Unexpected additional archive entries")
            cube
        }
    }

    fun thumbnail(path: String): Bitmap? {
        if (!path.startsWith("/lut/images/") || ".." in path || '\\' in path) return null
        val bytes = execute(Request.Builder().url(ORIGIN + path).build(), 2 * 1024 * 1024)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..4096 || bounds.outHeight !in 1..4096) return null
        val options = BitmapFactory.Options().apply {
            while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize.coerceAtLeast(1) > 800) {
                inSampleSize = inSampleSize.coerceAtLeast(1) * 2
            }
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun json(route: String, body: JSONObject): JSONObject = try {
        JSONObject(execute(request(route, body, "application/json"), 2 * 1024 * 1024).decodeToString())
    } catch (error: JSONException) {
        throw IOException("Invalid catalogue response", error)
    }

    private fun languageBody(): JSONObject = JSONObject()
        .put("language", if (Locale.getDefault().language == "zh") "zh-CN" else "en")

    private fun request(route: String, body: JSONObject, accept: String): Request = Request.Builder()
        .url("$ORIGIN/lutapi/v2/community/$route")
        .header("Accept", accept)
        .header("lutapp-api-key", "111")
        .post(body.toString().toRequestBody("application/json".toMediaType()))
        .build()

    @Suppress("DEPRECATION")
    private fun internetNetworks(): List<Network> {
        val preferred = connectivity.activeNetwork
        val bound = connectivity.boundNetworkForProcess
        return connectivity.allNetworks.mapNotNull { network ->
            val caps = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val cameraGateway = !validated && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                connectivity.getLinkProperties(network)?.routes.orEmpty().any { it.gateway?.hostAddress == "192.168.54.1" }
            if (!internet || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) ||
                cameraGateway || (network == bound && !validated && !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
            ) return@mapNotNull null
            val score = (if (validated) 2 else 0) + (if (network == preferred) 1 else 0)
            network to score
        }.sortedByDescending { it.second }.map { it.first }
    }

    /** Keeps a separate Internet route alive while the camera owns the local Wi-Fi. */
    fun keepInternetAvailable(): AutoCloseable {
        if (internetNetworks().any {
                connectivity.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            }
        ) return AutoCloseable {}
        val callback = object : ConnectivityManager.NetworkCallback() {}
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        try {
            connectivity.requestNetwork(request, callback)
        } catch (_: SecurityException) {
            return AutoCloseable {}
        } catch (_: IllegalArgumentException) {
            return AutoCloseable {}
        }
        return AutoCloseable { runCatching { connectivity.unregisterNetworkCallback(callback) } }
    }

    private fun execute(request: Request, maxBytes: Int): ByteArray {
        var networks = internetNetworks()
        if (networks.isEmpty()) {
            repeat(12) {
                if (networks.isEmpty()) {
                    try {
                        Thread.sleep(300)
                    } catch (error: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("LUT 请求已取消", error)
                    }
                    networks = internetNetworks()
                }
            }
        }
        if (networks.isEmpty()) throw LabConnectionException("没有可用的互联网连接。请开启移动数据或连接有网的 Wi-Fi。")
        var lastError: IOException? = null
        for (network in networks) {
            if (Thread.currentThread().isInterrupted) throw IOException("LUT 请求已取消")
            try {
                return executeOnNetwork(network, request, maxBytes)
            } catch (error: LabConnectionException) {
                throw error
            } catch (error: IOException) {
                lastError = error
            }
        }
        val message = when (lastError) {
            is UnknownHostException -> "无法解析松下 LUT 服务地址。请换一个网络再试。"
            is SocketTimeoutException -> "松下 LUT 服务响应超时，请重试。"
            else -> "无法连接松下 LUT 服务，请检查网络后重试。"
        }
        Diagnostics.warn("官方 LUT 网络请求失败：${lastError?.javaClass?.simpleName ?: "unknown"}")
        throw LabConnectionException(message, lastError)
    }

    private fun executeOnNetwork(network: Network, request: Request, maxBytes: Int): ByteArray {
        val onlineClient = synchronized(this) {
            val existing = boundClient
            if (existing?.first == network) existing.second else client.newBuilder()
                .socketFactory(network.socketFactory)
                .dns(object : Dns {
                    override fun lookup(hostname: String) = network.getAllByName(hostname).toList()
                })
                .build().also { boundClient = network to it }
        }
        onlineClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw LabConnectionException("松下 LUT 服务返回 HTTP ${response.code}，请稍后重试。")
            }
            val body = response.body ?: throw IOException("Missing response")
            return readBounded(body.byteStream(), maxBytes)
        }
    }

    private fun readBounded(input: InputStream, limit: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count == -1) return output.toByteArray()
            if (count == 0 || output.size() + count > limit) throw IOException("Invalid response size")
            output.write(buffer, 0, count)
        }
    }

    private var boundClient: Pair<android.net.Network, OkHttpClient>? = null

    private companion object {
        const val ORIGIN = "https://lumix-base.jpn.panasonic.com"
    }
}
