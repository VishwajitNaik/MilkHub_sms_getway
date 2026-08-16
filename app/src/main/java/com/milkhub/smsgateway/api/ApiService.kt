package com.milkhub.smsgateway.api

import com.milkhub.smsgateway.models.*
import com.google.gson.GsonBuilder
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.*
import java.util.concurrent.TimeUnit

interface ApiService {

    @POST("api/gateway/login")
    @Headers("Content-Type: application/json")
    suspend fun login(@Body request: LoginRequest): Response<LoginResponse>

    @GET("api/sms/pending")
    suspend fun getPendingSms(
        @Header("Authorization") authorization: String
    ): Response<PendingSmsResponse>

    @PUT("api/sms/update-status")
    @Headers("Content-Type: application/json")
    suspend fun updateSmsStatus(
        @Header("Authorization") authorization: String,
        @Body request: UpdateStatusRequest
    ): Response<Any>

    @POST("api/gateway/update-fcm-token")
    @Headers("Content-Type: application/json")
    suspend fun updateFcmToken(
        @Header("Authorization") authorization: String,
        @Body request: Map<String, String>
    ): Response<Any>

    @POST("api/gateway/heartbeat")
    @Headers("Content-Type: application/json")
    suspend fun sendHeartbeat(
        @Header("Authorization") authorization: String,
        @Body request: Map<String, String>
    ): Response<Any>

    @POST("api/gateway/test-fcm")
    suspend fun testFcm(
        @Header("Authorization") authorization: String
    ): Response<Any>

    companion object {
        private const val BASE_URL = "https://milkhub.in/"

        fun create(): ApiService {
            val logging = HttpLoggingInterceptor().apply {
                level = HttpLoggingInterceptor.Level.BODY
            }

            val client = OkHttpClient.Builder()
                .addInterceptor(logging)
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()

            val gson = GsonBuilder()
                .setLenient()
                .create()

            val retrofit = Retrofit.Builder()
                .baseUrl(BASE_URL)
                .client(client)
                .addConverterFactory(GsonConverterFactory.create(gson))
                .build()

            return retrofit.create(ApiService::class.java)
        }
    }
}