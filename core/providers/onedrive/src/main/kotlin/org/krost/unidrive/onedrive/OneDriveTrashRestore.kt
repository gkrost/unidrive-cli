package org.krost.unidrive.onedrive

import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.krost.unidrive.AuthenticationException
import org.krost.unidrive.TrashRestoreOutcome
import org.krost.unidrive.UnidriveJson
import org.krost.unidrive.onedrive.model.DriveItem

/**
 * #664: put an item of the OneDrive recycle bin back where it was, `POST /me/drive/items/{id}/restore` with no body: no
 * `parentReference` and no `name`, so Graph restores to the original place and never anywhere else. Graph documents the call
 * for OneDrive Personal only; a OneDrive for Business or SharePoint drive answers [TrashRestoreOutcome.Unsupported] (the drive
 * type is read from `GET /me/drive` first, once per restore: the provider cannot know it before it has been asked, so the
 * provider declares [org.krost.unidrive.Capability.RemoteTrashRestore] for every drive and this call refuses the ones that
 * cannot). An item of another user's drive (a shared id) is refused the same way: its recycle bin is not the caller's.
 *
 * Graph has no listing of the recycle bin, so the id is one the caller knows (the engine's own record of the delete). What
 * Graph answers, mapped:
 * - 200 and the restored item: [TrashRestoreOutcome.Restored] with the path its `parentReference` and name give;
 * - 404: the id is not in the recycle bin (never was, restored already, or emptied) - [TrashRestoreOutcome.NotInTrash];
 * - 409: a live item of that name is in the original folder - [TrashRestoreOutcome.NameTaken];
 * - an error whose Graph code says the parent is missing (`parentNotFound`, `parentItemNotFound`): [TrashRestoreOutcome.ParentGone];
 *   a message that merely mentions the parent (a 403 "access to the parent folder was denied") is not one.
 * Anything else is thrown as the provider's error, with the request id and a cut body, as every other write.
 */
internal suspend fun restoreOneDriveTrashItem(
    api: GraphApiService,
    id: String,
): TrashRestoreOutcome {
    if (SharedItemId.isShared(id)) return TrashRestoreOutcome.Unsupported
    if (!api.getDrive().driveType.equals(PERSONAL_DRIVE, ignoreCase = true)) return TrashRestoreOutcome.Unsupported
    val response = api.sendThrottled("${api.baseUrl}/me/drive/items/${id.encodeURLPathPart()}/restore", HttpMethod.Post) {
        contentType(ContentType.Application.Json)
        setBody("{}")
    }
    if (response.status.isSuccess()) return TrashRestoreOutcome.Restored(restoredPath(response))
    val body = response.bodyAsText()
    return when {
        response.status.value == HTTP_UNAUTHORIZED -> throw AuthenticationException("Authentication failed (401): restore")
        namesMissingParent(body) -> TrashRestoreOutcome.ParentGone
        response.status.value == HTTP_NOT_FOUND -> TrashRestoreOutcome.NotInTrash
        response.status.value == HTTP_CONFLICT -> TrashRestoreOutcome.NameTaken
        else -> throw GraphApiException("Restore failed: ${response.status} - ${body.take(ERROR_BODY_CAP)}", response.status.value)
    }
}

// The restored item's path from the answer's parentReference and name; null when the answer does not say.
@Suppress("TooGenericExceptionCaught", "SwallowedException") // an unreadable answer only costs the path: the restore has landed
private suspend fun restoredPath(response: HttpResponse): String? =
    try {
        val item = UnidriveJson.decodeFromString<DriveItem>(response.bodyAsText())
        val parent = item.parentReference?.decodedPath?.removePrefix("/drive/root:")
        val name = item.name
        if (name.isNullOrEmpty() || parent == null) null else (if (parent.isEmpty() || parent == "/") "" else parent) + "/" + name
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

// Graph's error object is {"error":{"code":"...","message":"..."}}; only a code that says the parent is missing means the folder
// the item came from is gone. A message that mentions the parent proves nothing (403 "access to the parent was denied" is a
// provider error). Read from the body text: the shape of the error is not the contract of a documented answer.
private fun namesMissingParent(body: String): Boolean {
    val error =
        try {
            UnidriveJson.parseToJsonElement(body).jsonObject["error"] as? JsonObject
        } catch (_: kotlinx.serialization.SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } ?: return false
    val code = (error["code"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
    return code.lowercase() in MISSING_PARENT_CODES
}

private val MISSING_PARENT_CODES = setOf("parentnotfound", "parentitemnotfound")

private const val PERSONAL_DRIVE = "personal"
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_NOT_FOUND = 404
private const val HTTP_CONFLICT = 409
private const val ERROR_BODY_CAP = 300
