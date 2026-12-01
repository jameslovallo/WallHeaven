package com.example.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URLDecoder

object FolderUtils {
    private const val TAG = "FolderUtils"
    private const val MIME_GOOGLE_DRIVE_FOLDER = "application/vnd.google-apps.folder"

    /** A single entry returned by [listChildrenOrNull]. */
    data class SafDocument(
        val uri: Uri,
        val name: String,
        val isDirectory: Boolean,
        val lastModified: Long = 0L,
        val canWrite: Boolean = false
    )

    private val CHILD_PROJECTION = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        DocumentsContract.Document.COLUMN_FLAGS
    )

    private val DOC_INFO_PROJECTION = arrayOf(
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_FLAGS
    )

    /**
     * Resolves a SAF tree URI string into its root document URI so all
     * operations go through [DocumentsContract] without `DocumentFile` wrappers.
     */
    fun treeRootUri(uriString: String): Uri? {
        if (uriString.isBlank()) return null
        return try {
            val treeUri = Uri.parse(uriString)
            val treeId = DocumentsContract.getTreeDocumentId(treeUri)
            DocumentsContract.buildDocumentUriUsingTree(treeUri, treeId)
        } catch (_: Exception) {
            null
        }
    }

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
                    treeRootUri(uriString)?.let { queryDisplayName(context, it) }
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
        // "acc=1;doc=encoded=...". Let callers fall back to display name.
        if (treePart.contains('=') || treePart.contains(';')) return ""
        return decodeSafSegment(treePart)
    }

    private fun decodeSafSegment(segment: String): String {
        val clean = segment.trim()
        if (!clean.contains(':')) return clean
        val volume = clean.substringBefore(':')
        val relPath = clean.substringAfter(':').trimStart('/')
        return when {
            volume.equals("primary", ignoreCase = true) -> relPath.ifBlank { "Internal Storage" }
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
        } catch (e: Exception) {
            Log.w(TAG, "takePersistableUriPermission(flags=$primaryFlags) failed for $uri, retrying READ-only", e)
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (ex: Exception) {
                Log.e(TAG, "takePersistableUriPermission READ fallback failed for $uri", ex)
            }
        }
    }

    fun canReadFolder(context: Context, uriString: String): Boolean {
        val rootDocUri = treeRootUri(uriString) ?: return false
        return try {
            context.contentResolver.query(
                rootDocUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null
            )?.use { it.moveToFirst() } == true
        } catch (_: Exception) {
            false
        }
    }

    fun canWriteDirectory(context: Context, dirUri: Uri): Boolean {
        return try {
            context.contentResolver.query(
                dirUri,
                arrayOf(DocumentsContract.Document.COLUMN_FLAGS),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return false
                val idx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
                if (idx < 0) return false
                val flags = cursor.getInt(idx)
                (flags and DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE) != 0 ||
                    (flags and DocumentsContract.Document.FLAG_SUPPORTS_WRITE) != 0
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun queryDisplayName(context: Context, docUri: Uri): String? {
        return try {
            context.contentResolver.query(docUri, DOC_INFO_PROJECTION, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return null
                val idx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                if (idx >= 0) c.getString(idx) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Lists direct children of a SAF directory in a single ContentResolver query.
     * Returns null when the directory cannot be listed (provider failure / missing permission).
     */
    fun listChildrenOrNull(context: Context, dirUri: Uri): List<SafDocument>? {
        val documentId = documentIdOf(dirUri) ?: return null
        val childrenUri = try {
            DocumentsContract.buildChildDocumentsUriUsingTree(dirUri, documentId)
        } catch (_: Exception) {
            return null
        }

        val cursor = try {
            context.contentResolver.query(childrenUri, CHILD_PROJECTION, null, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "ContentResolver query failed for $childrenUri", e)
            return null
        } ?: return null

        val result = ArrayList<SafDocument>()
        cursor.use { c ->
            val idIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            if (idIndex < 0) return null
            val nameIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val modifiedIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            val flagsIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)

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
                val flags = if (flagsIndex >= 0 && !c.isNull(flagsIndex)) c.getInt(flagsIndex) else 0
                result.add(
                    SafDocument(
                        uri = childUri,
                        name = name,
                        isDirectory = isDirectoryMimeType(mimeType),
                        lastModified = lastModified,
                        canWrite = (flags and DocumentsContract.Document.FLAG_SUPPORTS_WRITE) != 0
                    )
                )
            }
        }
        return result
    }

    fun listChildren(context: Context, dirUri: Uri): List<SafDocument> =
        listChildrenOrNull(context, dirUri).orEmpty()

    fun findChild(context: Context, dirUri: Uri, name: String): SafDocument? =
        listChildren(context, dirUri).firstOrNull { it.name.equals(name, ignoreCase = true) }

    fun createFile(context: Context, parentDirUri: Uri, mimeType: String, displayName: String): Uri? {
        return try {
            DocumentsContract.createDocument(context.contentResolver, parentDirUri, mimeType, displayName)
        } catch (e: Exception) {
            Log.w(TAG, "createDocument($displayName) failed", e)
            null
        }
    }

    fun getOrCreateDirectory(context: Context, parentDirUri: Uri, name: String): Uri? {
        findChild(context, parentDirUri, name)?.takeIf { it.isDirectory }?.let { return it.uri }
        return createFile(context, parentDirUri, DocumentsContract.Document.MIME_TYPE_DIR, name)
    }

    fun ensureNomedia(context: Context, dirUri: Uri, existingChildren: List<SafDocument>? = null) {
        val hasNomedia = existingChildren?.any { it.name.equals(".nomedia", ignoreCase = true) }
            ?: (findChild(context, dirUri, ".nomedia") != null)
        if (!hasNomedia) {
            createFile(context, dirUri, "application/octet-stream", ".nomedia")
        }
    }

    fun deleteDocument(context: Context, docUri: Uri): Boolean {
        try {
            if (DocumentsContract.deleteDocument(context.contentResolver, docUri)) return true
        } catch (e: Exception) {
            Log.w(TAG, "DocumentsContract.deleteDocument failed for $docUri", e)
        }
        return try {
            context.contentResolver.delete(docUri, null, null) > 0
        } catch (e: Exception) {
            Log.w(TAG, "ContentResolver.delete failed for $docUri", e)
            false
        }
    }

    fun readText(context: Context, uri: Uri): String? {
        return context.contentResolver.openInputStream(uri)?.use { stream ->
            stream.bufferedReader().use { it.readText() }
        }
    }

    fun writeText(context: Context, targetUri: Uri, text: String): Boolean =
        writeBytes(context, targetUri, text.toByteArray(Charsets.UTF_8))

    fun writeBytes(context: Context, targetUri: Uri, bytes: ByteArray): Boolean {
        for (mode in listOf("wt", "w")) {
            try {
                val out = context.contentResolver.openOutputStream(targetUri, mode) ?: continue
                out.use {
                    it.write(bytes)
                    it.flush()
                }
                return true
            } catch (e: Exception) {
                Log.w(TAG, "openOutputStream($targetUri, \"$mode\") failed: ${e.message}")
            }
        }
        return try {
            val out = context.contentResolver.openOutputStream(targetUri) ?: return false
            out.use {
                it.write(bytes)
                it.flush()
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "openOutputStream($targetUri) failed", e)
            false
        }
    }

    fun readStreamBytes(input: InputStream): ByteArray {
        val bos = ByteArrayOutputStream()
        input.copyTo(bos)
        return bos.toByteArray()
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

    private fun isDirectoryMimeType(mimeType: String?): Boolean {
        return mimeType == DocumentsContract.Document.MIME_TYPE_DIR ||
            mimeType == MIME_GOOGLE_DRIVE_FOLDER
    }
}
