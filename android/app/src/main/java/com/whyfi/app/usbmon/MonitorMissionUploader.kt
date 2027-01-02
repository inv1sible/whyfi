package com.whyfi.app.usbmon

import com.google.gson.annotations.SerializedName
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okio.Okio
import okhttp3.RequestBody
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Header
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part

private data class UploadReceipt(@SerializedName("id") val id: String)

private interface MonitorUploadApi {
    @Multipart
    @POST("monitor-missions/upload/")
    suspend fun upload(
        @Header("Authorization") authorization: String,
        @Part("id") id: okhttp3.RequestBody,
        @Part report: MultipartBody.Part?,
        @Part log: MultipartBody.Part,
        @Part pcap: MultipartBody.Part?,
    ): Response<UploadReceipt>
}

/**
 * Uploads one mission: the log always (the server imports its AP readings),
 * the PDF if one was made, the PCAP only when [includePcap] (Wi‑Fi). Open
 * missions too; uploading again replaces the server copy. Local files stay.
 */
object MonitorMissionUploader {
    /** The server's one-sentence reason, e.g. which file is too large (413). */
    fun serverDetail(response: Response<*>): String? = runCatching {
        val text = response.errorBody()?.string().orEmpty().take(2_000)
        com.google.gson.JsonParser.parseString(text).asJsonObject.get("detail").asString.trim().take(200).takeIf { it.isNotEmpty() }
    }.getOrNull()

    suspend fun upload(context: android.content.Context, mission: MonitorMission.Stored, backendUrl: String, token: String, includePcap: Boolean = true,
                       uploadedNote: String? = null,
                       onProgress: ((sent: Long, total: Long) -> Unit)? = null): String =
        withContext(Dispatchers.IO) {
            if (!mission.log.isFile) return@withContext "No mission log to upload."
            if (backendUrl.isBlank() || token.isBlank()) return@withContext "Configure backend URL and sensor token in Settings."
            val base = backendUrl.trimEnd('/') + "/api/v1/"
            val logCopy = java.io.File.createTempFile("mission-upload", ".jsonl")
            try {
                val logBytes = MonitorMission.copyLog(mission.log, logCopy) // scrubbed on copy
                val client = OkHttpClient.Builder()
                    .writeTimeout(15, TimeUnit.MINUTES)
                    .readTimeout(2, TimeUnit.MINUTES)
                    .build()
                val api = Retrofit.Builder().baseUrl(base).client(client)
                    .addConverterFactory(GsonConverterFactory.create())
                    .build().create(MonitorUploadApi::class.java)
                // A counting wrapper (user 2027-01-02: "a progress sign") —
                // bytes actually handed to the sink, across all parts.
                var sentHere = 0L
                val totalBytes = listOfNotNull(mission.report.takeIf { it.isFile }, logCopy,
                    mission.pcap?.takeIf { includePcap && it.isFile }).sumOf { it.length() }
                fun part(name: String, file: java.io.File, fileName: String, mediaType: String): MultipartBody.Part =
                    MultipartBody.Part.createFormData(name, fileName,
                        ProgressBody(RequestBody.create(MediaType.parse(mediaType), file)) { n ->
                            sentHere += n
                            onProgress?.invoke(sentHere, totalBytes)
                        })
                val response = api.upload(
                    "Token $token",
                    RequestBody.create(MediaType.parse("text/plain"), mission.directory.name),
                    mission.report.takeIf { it.isFile }?.let { part("report", it, "report.pdf", "application/pdf") },
                    part("log", logCopy, "mission.jsonl", "application/x-ndjson"),
                    mission.pcap?.takeIf { includePcap && it.isFile }?.let { part("pcap", it, "capture.pcap", "application/vnd.tcpdump.pcap") },
                )
                if (response.isSuccessful && response.body()?.id == mission.directory.name) {
                    // The terminal note lands INSIDE the marker (security
                    // review 17): the marker advances by exactly its bytes,
                    // so concurrent capture data still reads as new.
                    val noteBytes = uploadedNote?.let {
                        MonitorMission.append(
                            MonitorMission.Files(mission.directory, mission.pcap, mission.report, mission.log),
                            "upload_phase", it)
                    } ?: 0L
                    MonitorMission.markUploaded(mission, logBytes + noteBytes)
                    "Uploaded" + (if (mission.pcap != null && !includePcap) " (PCAP waits for Wi‑Fi)" else "") + ". Local files retained."
                } else "Upload failed (HTTP ${response.code()})." + (serverDetail(response)?.let { " $it" } ?: "")
            } catch (e: Exception) {
                "Upload failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                logCopy.delete()
            }
        }
    /** Wraps a body, reporting bytes as they are handed to the sink. */
    private class ProgressBody(
        private val plain: RequestBody,
        private val onBytes: (Long) -> Unit,
    ) : RequestBody() {
        override fun contentType() = plain.contentType()
        override fun contentLength() = plain.contentLength()
        override fun writeTo(sink: okio.BufferedSink) {
            val forward = object : okio.ForwardingSink(sink) {
                override fun write(source: okio.Buffer, byteCount: Long) {
                    super.write(source, byteCount)
                    onBytes(byteCount)
                }
            }
            // FLUSH, never close (closing the shared sink mid-multipart
            // would truncate the body — security review 14): the wrapping
            // buffer may hold the body's tail.
            val buffered = Okio.buffer(forward)
            plain.writeTo(buffered)
            buffered.flush()
        }
    }
}
