package com.milkhub.smsgateway.models

import com.google.gson.annotations.SerializedName

data class LoginRequest(
    @SerializedName("phone") val phone: String,
    @SerializedName("password") val password: String,
    @SerializedName("deviceId") val deviceId: String
)

data class LoginResponse(
    @SerializedName("success") val success: Boolean,
    @SerializedName("message") val message: String?,
    @SerializedName("data") val data: LoginData?
)

data class LoginData(
    @SerializedName("token") val token: String,
    @SerializedName("owner") val owner: OwnerInfo
)

data class OwnerInfo(
    @SerializedName("id") val id: String,
    @SerializedName("name") val name: String,
    @SerializedName("phone") val phone: String,
    @SerializedName("dairyName") val dairyName: String,
    @SerializedName("registerNo") val registerNo: Int
)

data class PendingSmsResponse(
    @SerializedName("success") val success: Boolean,
    @SerializedName("data") val data: List<PendingSms>,
    @SerializedName("count") val count: Int
)

data class PendingSms(
    @SerializedName("_id") val id: String,
    @SerializedName("mobile") val mobile: String,
    @SerializedName("customerName") val customerName: String,
    @SerializedName("message") val message: String,
    @SerializedName("status") val status: String
)

data class UpdateStatusRequest(
    @SerializedName("smsId") val smsId: String,
    @SerializedName("status") val status: String,
    @SerializedName("errorMessage") val errorMessage: String? = null
)