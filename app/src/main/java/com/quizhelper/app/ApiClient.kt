package com.quizhelper.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Kết quả chung của cả 3 API (init, redeem, solve).
 * ok = true nghĩa là máy chủ xử lý thành công.
 */
class ApiResult(
    val ok: Boolean,
    val message: String,
    val credits: Int?,
    val answer: String?,
    val errorCode: String?
)

object ApiClient {

    private const val NETWORK_ERROR_MESSAGE =
        "Không kết nối được máy chủ. Hãy kiểm tra mạng rồi thử lại."

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val jpegMediaType = "image/jpeg".toMediaType()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(AppConfig.CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .writeTimeout(AppConfig.WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(AppConfig.READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    /** POST /api/init: tạo thiết bị mới (tặng Credit) hoặc lấy số dư hiện tại. */
    suspend fun initDevice(uid: String): ApiResult = withContext(Dispatchers.IO) {
        val bodyJson = JSONObject().put("uid", uid).toString()
        val request = Request.Builder()
            .url(AppConfig.API_INIT_URL)
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()
        execute(request)
    }

    /** POST /api/redeem: đổi mã Code 8 ký tự lấy Credit. */
    suspend fun redeem(uid: String, code: String): ApiResult = withContext(Dispatchers.IO) {
        val bodyJson = JSONObject().put("uid", uid).put("code", code).toString()
        val request = Request.Builder()
            .url(AppConfig.API_REDEEM_URL)
            .post(bodyJson.toRequestBody(jsonMediaType))
            .build()
        execute(request)
    }

    /** POST /api/solve: gửi ảnh JPEG câu hỏi để AI giải. mode là "normal" (2 Credit) hoặc "high" (3 Credit). */
    suspend fun solve(uid: String, jpegBytes: ByteArray, mode: String): ApiResult = withContext(Dispatchers.IO) {
        val multipartBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("uid", uid)
            .addFormDataPart("mode", mode)
            .addFormDataPart("image", "question.jpg", jpegBytes.toRequestBody(jpegMediaType))
            .build()
        val request = Request.Builder()
            .url(AppConfig.API_SOLVE_URL)
            .post(multipartBody)
            .build()
        execute(request)
    }

    private fun execute(request: Request): ApiResult {
        return try {
            client.newCall(request).execute().use { response ->
                val bodyText = response.body?.string().orEmpty()
                parseResponse(bodyText, response.code)
            }
        } catch (error: IOException) {
            ApiResult(false, NETWORK_ERROR_MESSAGE, null, null, "network")
        }
    }

    private fun parseResponse(bodyText: String, httpCode: Int): ApiResult {
        return try {
            val json = JSONObject(bodyText)
            val ok = json.optBoolean("ok", false)
            val message = json.optString("message", "")
            val credits = if (json.has("credits") && !json.isNull("credits")) {
                json.optInt("credits")
            } else {
                null
            }
            val answer = if (json.has("answer") && !json.isNull("answer")) {
                json.optString("answer")
            } else {
                null
            }
            val errorCode = if (json.has("code") && !json.isNull("code")) {
                json.optString("code")
            } else {
                null
            }
            val finalMessage = when {
                message.isNotBlank() -> message
                ok -> ""
                else -> "Máy chủ báo lỗi (mã HTTP $httpCode). Hãy thử lại sau."
            }
            ApiResult(ok, finalMessage, credits, answer, errorCode)
        } catch (error: JSONException) {
            ApiResult(
                false,
                "Máy chủ trả về dữ liệu lạ (mã HTTP $httpCode). Hãy thử lại sau.",
                null,
                null,
                "bad_response" 
            )
        }
    }
}
