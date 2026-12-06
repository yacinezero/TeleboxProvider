package com.telebox

import android.util.Log
import okhttp3.Interceptor
import okhttp3.Response

object Trace {
    fun d(stage: String, message: String) =
        Log.d("TeleboxTrace", "$stage | $message")
}

class NetLog : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val started = System.currentTimeMillis()
        val request = chain.request()
        val response = chain.proceed(request)
        Trace.d("net", "${request.url.host}${request.url.encodedPath} code=${response.code} ms=${System.currentTimeMillis() - started}")
        return response
    }
}
