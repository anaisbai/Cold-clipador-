package com.coldclipador

import android.content.Context
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

/**
 * Consulta o estado remoto em public.app_control.
 * Usa ETag para evitar baixar novamente o mesmo estado quando o servidor
 * informa que a representação não mudou.
 */
object SupabaseAppControl {
    private const val PROJECT_URL = "https://kkiqfepxrkdjkjknnjoz.supabase.co"
    private const val PUBLISHABLE_KEY = "sb_publishable_Dame9qzZt-41FOlDOVPKLA_shg1XiRS"
    private const val PREFS = "supabase_control_cache"
    private const val KEY_STATUS = "last_status"
    private const val KEY_ETAG = "etag"

    /**
     * true = ativo; false = desativado; null = não foi possível consultar.
     * A sincronização impede que Activity e Service façam a mesma consulta ao mesmo tempo.
     */
    @Synchronized
    fun isAppActive(context: Context): Boolean? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var connection: HttpURLConnection? = null
        return try {
            val endpoint = URL(
                "$PROJECT_URL/rest/v1/app_control?select=status&order=id.desc&limit=1"
            )
            connection = (endpoint.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2000
                readTimeout = 2000
                useCaches = false
                setRequestProperty("apikey", PUBLISHABLE_KEY)
                setRequestProperty("Authorization", "Bearer $PUBLISHABLE_KEY")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Accept-Encoding", "gzip")
                prefs.getString(KEY_ETAG, null)?.takeIf { it.isNotBlank() }?.let {
                    setRequestProperty("If-None-Match", it)
                }
            }

            when (connection.responseCode) {
                HttpURLConnection.HTTP_NOT_MODIFIED -> {
                    if (prefs.contains(KEY_STATUS)) prefs.getBoolean(KEY_STATUS, false) else null
                }
                HttpURLConnection.HTTP_OK -> {
                    val body = connection.inputStream.bufferedReader().use { it.readText() }
                    val rows = JSONArray(body)
                    val active = if (rows.length() == 0) {
                        false
                    } else {
                        rows.getJSONObject(0).optString("status")
                            .equals("active", ignoreCase = true)
                    }
                    prefs.edit().putBoolean(KEY_STATUS, active).apply()
                    connection.getHeaderField("ETag")?.takeIf { it.isNotBlank() }?.let {
                        prefs.edit().putString(KEY_ETAG, it).apply()
                    }
                    active
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }
}
