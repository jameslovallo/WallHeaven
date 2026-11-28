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
                    ?: uri.lastPathSegment?.let { decodeSafSegment(it) }
                    ?: uriString
            }
        } catch (_: Exception) {
            extractDisplayPathFromUriString(uriString).ifBlank { uriString }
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
}
