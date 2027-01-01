package pro.progr.authgoogle

import com.google.gson.annotations.SerializedName
import okhttp3.OkHttpClient
import pro.progr.authkit.AuthSessionResult
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.POST
import java.util.concurrent.TimeUnit

data class GoogleAuthConfig(val keyServiceBaseUrl: String, val authApiBaseUrl: String, val webClientId: String) {
    init {
        require(keyServiceBaseUrl.startsWith("https://") && keyServiceBaseUrl.endsWith("/"))
        require(authApiBaseUrl.startsWith("https://") && authApiBaseUrl.endsWith("/"))
    }
}
internal data class GoogleSignInRequest(@SerializedName("googleIdToken") val googleIdToken: String, @SerializedName("deviceId") val deviceId: String)
internal data class GoogleDeleteRequest(@SerializedName("googleIdToken") val googleIdToken: String)
internal data class GoogleDeleteResponse(@SerializedName("deleted") val deleted: Boolean)
internal data class GoogleSessionResponse(
    @SerializedName("sessionId") val sessionId: String,
    @SerializedName("sessionSecret") val sessionSecret: String,
    @SerializedName("personalEncryptionKey") val personalEncryptionKey: String,
    @SerializedName("personalEncryptionKeyVersion") val personalEncryptionKeyVersion: Int,
    @SerializedName("name") val name: String?
) {
    fun toSession() = AuthSessionResult(sessionId, sessionSecret, personalEncryptionKey, personalEncryptionKeyVersion, name)
}
internal interface GoogleKeyServiceApi {
    @POST("auth/google")
    suspend fun signIn(@Body body: GoogleSignInRequest): Response<GoogleSessionResponse>
    @POST("auth/google/delete")
    suspend fun deleteAccount(@Body body: GoogleDeleteRequest): Response<GoogleDeleteResponse>
}
internal object GoogleApiProvider {
    fun api(config: GoogleAuthConfig): GoogleKeyServiceApi {
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
        return Retrofit.Builder().baseUrl(config.keyServiceBaseUrl).client(client)
            .addConverterFactory(GsonConverterFactory.create()).build().create(GoogleKeyServiceApi::class.java)
    }
}
