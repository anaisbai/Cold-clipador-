package com.coldclipador

import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

/**
 * Consulta o estado remoto do aplicativo na tabela public.app_control.
 * A chave publishable é própria para clientes e o acesso de leitura é limitado por RLS.
 */
object SupabaseAppControl {
    private const val PROJECT_URL = "https://kkiqfepxrkdjkjknnjoz.supabase.co"
    private const val PUBLISHABLE_KEY = "sb_publishable_Dame9qzZt-41FOlDOVPKLA_shg1XiRS"

    /**
     * true = ativo; false = desativado; null = não foi possível consultar.
     */
    fun isAppActive(): Boolean? {
        var connection: HttpURLConnection? = null
        return try {
            val endpoint = URL(
                "$PROJECT_URL/rest/v1/app_control?select=status&order=id.desc&limit=1"
            )
            connection = (endpoint.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2000
                readTimeout = 2000
                setRequestProperty("apikey", PUBLISHABLE_KEY)
                setRequestProperty("Authorization", "Bearer $PUBLISHABLE_KEY")
                setRequestProperty("Accept", "application/json")
            }

            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                null
            } else {
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                val rows = JSONArray(body)
                if (rows.length() == 0) {
                    false
                } else {
                    rows.getJSONObject(0).optString("status")
                        .equals("active", ignoreCase = true)
                }
            }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }
}
