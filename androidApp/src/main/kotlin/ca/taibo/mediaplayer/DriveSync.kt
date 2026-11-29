package ca.taibo.mediaplayer

import android.app.PendingIntent
import android.content.Context
import ca.taibo.mediaplayer.app.SyncBackend
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Shows Google's consent screen. Set by the visible activity; null while the app is in the background. */
fun interface ConsentLauncher {
    suspend fun launch(intent: PendingIntent): AuthorizationResult?
}

/**
 * Keeps one JSON document in the Drive app data folder, which only this app can see.
 * Needs an Android OAuth client for this package and signing key in Google Cloud.
 */
class DriveSyncBackend(private val context: Context, private val client: HttpClient = HttpClient()) : SyncBackend {
    @Volatile
    var consent: ConsentLauncher? = null

    override suspend fun pull(): String? {
        val token = token()
        val id = fileId(token) ?: return null
        val response = client.get("$API/files/$id?alt=media") { auth(token) }
        return response.checked().bodyAsText()
    }

    override suspend fun push(document: String) {
        val token = token()
        val id = fileId(token)
        if (id == null) {
            val boundary = "media-player-sync"
            val body = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n" +
                """{"name":"$FILE","parents":["appDataFolder"]}""" +
                "\r\n--$boundary\r\nContent-Type: application/json\r\n\r\n$document\r\n--$boundary--"
            client.post("$UPLOAD/files?uploadType=multipart") {
                auth(token)
                contentType(ContentType.parse("multipart/related; boundary=$boundary"))
                setBody(body)
            }.checked()
        } else {
            client.patch("$UPLOAD/files/$id?uploadType=media") {
                auth(token)
                contentType(ContentType.Application.Json)
                setBody(document)
            }.checked()
        }
    }

    private suspend fun fileId(token: String): String? {
        val q = "name='$FILE'".encodeURLParameter()
        val json = client.get("$API/files?spaces=appDataFolder&q=$q&fields=files(id)") { auth(token) }.checked().bodyAsText()
        return Json.parseToJsonElement(json).jsonObject["files"]?.jsonArray?.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.content
    }

    private suspend fun token(): String {
        val request = AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(DRIVE_APPDATA))).build()
        var result = Identity.getAuthorizationClient(context).authorize(request).await()
        if (result.hasResolution()) {
            val launcher = consent ?: error("Open the app to sign in to Google Drive")
            result = launcher.launch(result.pendingIntent!!) ?: error("Google Drive access wasn't granted")
        }
        return result.accessToken ?: error("Google Drive access wasn't granted")
    }

    private fun io.ktor.client.request.HttpRequestBuilder.auth(token: String) = header("Authorization", "Bearer $token")

    private suspend fun HttpResponse.checked(): HttpResponse {
        if (!status.isSuccess()) error("Google Drive answered ${status.value}: ${bodyAsText().take(200)}")
        return this
    }

    private companion object {
        const val API = "https://www.googleapis.com/drive/v3"
        const val UPLOAD = "https://www.googleapis.com/upload/drive/v3"
        const val FILE = "media-player-sync.json"
        const val DRIVE_APPDATA = "https://www.googleapis.com/auth/drive.appdata"
    }
}

/** Bridges an activity result into a suspending call. */
class PendingConsent {
    private var waiting: CompletableDeferred<AuthorizationResult?>? = null

    fun start(): CompletableDeferred<AuthorizationResult?> = CompletableDeferred<AuthorizationResult?>().also { waiting = it }

    fun finish(result: AuthorizationResult?) {
        waiting?.complete(result)
        waiting = null
    }
}
