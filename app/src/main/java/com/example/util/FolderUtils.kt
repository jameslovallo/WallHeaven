package com.example.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.net.URLDecoder

object FolderUtils {
    private const val TAG = "FolderUtils"

    /** A single entry returned by [listChildren]. */
    data class SafDocument(
        val uri: Uri,
        val name: String,
        val isDirectory: Boolean,
        val lastModified: Long = 0L
    )

    private val CHILD_PROJECTION = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED
    )

    /**
     * Converts a SAF tree URI (e.g. `content://.../tree/primary%3APictures%2FWalle`)
     * into a readable folder path such as `"Pictures/Walle"`.
     */
    fun formatFolderDisplayName(context: Context?, uriString: String): String {
        if (uriString.isBlank()) return ""
        return try {
            val uri = Uri.parse(uriString)
            val fromUri = extractDisplayPathFromUriString(uriString)
            if (fromUri.isNotBlank()) {
                fromUri
            } else {
                val docName = if (context != null) {
                    try {
                        DocumentFile.fromTreeUri(context, uri)?.name
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }
                docName?.takeIf { it.isNotBlank() }
                    ?: providerFallbackLabel(uri)
                    ?: uri.lastPathSegment?.let { decodeSafSegment(it) }?.takeIf { it.isNotBlank() }
                    ?: uriString
            }
        } catch (_: Exception) {
            extractDisplayPathFromUriString(uriString).ifBlank { uriString }
        }
    }

    private fun providerFallbackLabel(uri: Uri): String? {
        val authority = uri.authority?.lowercase() ?: return null
        return when {
            authority.contains("docs") -> "Google Drive"
            authority.contains("onedrive") || authority.contains("skydrive") -> "OneDrive"
            authority.contains("dropbox") -> "Dropbox"
            else -> null
        }
    }

    /**
     * Pure-Kotlin parser for SAF tree URI strings so folder display formatting
     * works identically at runtime and in JVM unit tests.
     */
    fun extractDisplayPathFromUriString(uriString: String): String {
        if (uriString.isBlank()) return ""
        val decoded = try {
            URLDecoder.decode(uriString, "UTF-8")
        } catch (_: Exception) {
            uriString
        }
        val treePart = when {
            decoded.contains("/tree/") -> decoded.substringAfterLast("/tree/").substringBefore("/document/")
            decoded.startsWith("file://") -> decoded.removePrefix("file://").trimEnd('/')
            else -> decoded.substringAfterLast('/')
        }
        if (treePart.isBlank()) return ""
        // Cloud providers (e.g. Google Drive) use opaque tree ids such as
        // "acc=1;doc=encoded=...". Those are not human-readable paths, so let
        // callers fall back to the document's display name instead.
        if (treePart.contains('=') || treePart.contains(';')) return ""
        return decodeSafSegment(treePart)
    }

    private fun decodeSafSegment(segment: String): String {
        val clean = segment.trim()
        if (!clean.contains(':')) return clean
        val volume = clean.substringBefore(':')
        val relPath = clean.substringAfter(':').trimStart('/')
        return when {
            volume.equals("primary", ignoreCase = true) -> {
                if (relPath.isNotBlank()) relPath else "Internal Storage"
            }
            relPath.isNotBlank() -> "$volume/$relPath"
            else -> volume
        }
    }

    /**
     * Persists SAF tree URI permissions, falling back to READ-only if the
     * provider does not grant persistable WRITE access.
     */
    fun persistFolderUriPermission(context: Context, intentData: Intent?, uri: Uri) {
        val grantedFlags = (intentData?.flags ?: 0) and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        val primaryFlags = if (grantedFlags != 0) {
            grantedFlags
        } else {
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        }
        try {
            context.contentResolver.takePersistableUriPermission(uri, primaryFlags)
            Log.d(TAG, "Persisted URI grant (flags=$primaryFlags) for $uri")
        } catch (e: Exception) {
            Log.w(TAG, "takePersistableUriPermission(flags=$primaryFlags) failed for $uri, retrying READ-only", e)
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
                Log.d(TAG, "Persisted READ-only URI grant for $uri")
            } catch (ex: Exception) {
                Log.e(TAG, "takePersistableUriPermission READ fallback failed for $uri", ex)
            }
        }
    }

    fun isAllFilesAccessGranted(): Boolean {
        return try {
            Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()
        } catch (_: Exception) {
            false
        }
    }

    fun treeUriToFile(uriString: String): File? {
        if (uriString.isBlank()) return null
        return try {
            val treeUri = Uri.parse(uriString)
            val treeId = try {
                DocumentsContract.getTreeDocumentId(treeUri)
            } catch (_: Exception) {
                val decoded = URLDecoder.decode(uriString, "UTF-8")
                if (decoded.contains("/tree/")) {
                    decoded.substringAfterLast("/tree/").substringBefore("/document/")
                } else {
                    return null
                }
            }
            val parts = treeId.split(":", limit = 2)
            val volume = parts.getOrNull(0) ?: return null
            val relPath = parts.getOrNull(1)?.let { URLDecoder.decode(it, "UTF-8") } ?: ""
            val base = when (volume.lowercase()) {
                "primary" -> "/storage/emulated/0"
                else -> "/storage/$volume"
            }
            val file = File(base, relPath)
            if (file.exists() && file.isDirectory) file else null
        } catch (_: Exception) {
            null
        }
    }

    fun canReadFolder(context: Context, uriString: String): Boolean {
        if (uriString.isBlank()) return false
        return try {
            val uri = Uri.parse(uriString)
            val doc = DocumentFile.fromTreeUri(context, uri)
            if (doc != null && doc.exists() && doc.canRead()) {
                return true
            }
            if (isAllFilesAccessGranted()) {
                val fileDir = treeUriToFile(uriString)
                if (fileDir != null && fileDir.exists() && fileDir.isDirectory && fileDir.canRead()) {
                    return true
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Lists the direct children of a SAF directory in a single provider query.
     *
     * `DocumentFile.listFiles()` returns lazy documents, and every call to
     * `name` / `isDirectory` / `lastModified` performs its own ContentResolver
     * query. On cloud providers such as Google Drive each of those is a network
     * round trip, so scanning a folder with N files costs O(N) queries and
     * appears to hang. This helper fetches everything the scanner needs with one
     * query per directory instead.
     *
     * @return the children, or null when the directory could not be listed, so
     * callers that prune data can distinguish an empty folder from a transient
     * provider failure.
     */
    fun listChildrenOrNull(context: Context, dirUri: Uri): List<SafDocument>? {
        val fast = try {
            queryChildren(context, dirUri)
        } catch (e: Exception) {
            Log.w(TAG, "Fast SAF listing failed for $dirUri, falling back to DocumentFile", e)
            null
        }
        if (fast != null) return fast

        return try {
            // DocumentFile can only resolve a directory when its URI is the
            // tree root; child document URIs need the parent, which the fast
            // path already handles for every DocumentsContract provider.
            val treeDocId = try {
                DocumentsContract.getTreeDocumentId(dirUri)
            } catch (_: Exception) {
                null
            }
            val docId = documentIdOf(dirUri)
            val dir = if (treeDocId != null && docId == treeDocId) {
                DocumentFile.fromTreeUri(context, dirUri)
            } else {
                null
            } ?: return null
            dir.listFiles().mapNotNull { child ->
                val name = try {
                    child.name
                } catch (_: Exception) {
                    null
                } ?: return@mapNotNull null
                SafDocument(
                    uri = child.uri,
                    name = name,
                    isDirectory = try {
                        child.isDirectory
                    } catch (_: Exception) {
                        false
                    },
                    lastModified = try {
                        child.lastModified()
                    } catch (_: Exception) {
                        0L
                    }
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Fallback SAF listing failed for $dirUri", e)
            null
        }
    }

    /** Like [listChildrenOrNull] but returns an empty list on failure. */
    fun listChildren(context: Context, dirUri: Uri): List<SafDocument> {
        return listChildrenOrNull(context, dirUri).orEmpty()
    }

    /** Finds a direct child by display name (case-insensitive). */
    fun findChild(context: Context, dirUri: Uri, name: String): SafDocument? {
        return listChildren(context, dirUri).firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    private fun queryChildren(context: Context, dirUri: Uri): List<SafDocument>? {
        val documentId = documentIdOf(dirUri) ?: return null
        val childrenUri = try {
            DocumentsContract.buildChildDocumentsUriUsingTree(dirUri, documentId)
        } catch (_: Exception) {
            return null
        }

        val result = ArrayList<SafDocument>()
        val cursor = try {
            context.contentResolver.query(childrenUri, CHILD_PROJECTION, null, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "ContentResolver query failed for $childrenUri", e)
            return null
        }
        cursor?.use { c ->
            val idIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            if (idIndex < 0) return null
            val nameIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val modifiedIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

            while (c.moveToNext()) {
                val childId = c.getString(idIndex) ?: continue
                val childUri = try {
                    DocumentsContract.buildDocumentUriUsingTree(dirUri, childId)
                } catch (_: Exception) {
                    continue
                }
                val name = (if (nameIndex >= 0) c.getString(nameIndex) else null)
                    ?: childUri.lastPathSegment?.substringAfterLast('/')
                    ?: continue
                val mimeType = if (mimeIndex >= 0) c.getString(mimeIndex) else null
                val lastModified = if (modifiedIndex >= 0 && !c.isNull(modifiedIndex)) {
                    c.getLong(modifiedIndex)
                } else {
                    0L
                }
                result.add(
                    SafDocument(
                        uri = childUri,
                        name = name,
                        isDirectory = isDirectoryMimeType(mimeType),
                        lastModified = lastModified
                    )
                )
            }
        } ?: return null

        return result
    }

    private fun documentIdOf(uri: Uri): String? {
        return try {
            DocumentsContract.getDocumentId(uri)
        } catch (_: Exception) {
            try {
                DocumentsContract.getTreeDocumentId(uri)
            } catch (_: Exception) {
                null
            }
        }
    }

    /**
     * SAF requires directories to report [DocumentsContract.Document.MIME_TYPE_DIR],
     * but some cloud providers (Google Drive) expose their own folder MIME type.
     */
    private fun isDirectoryMimeType(mimeType: String?): Boolean {
        return mimeType == DocumentsContract.Document.MIME_TYPE_DIR ||
            mimeType == "application/vnd.google-apps.folder"
    }
}
