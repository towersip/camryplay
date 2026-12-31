package com.camry.play.update

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * 极简零依赖只读 ContentProvider，替代 AndroidX FileProvider 向系统安装器共享下载好的 APK。
 * 严格限定在 cacheDir/update/ 目录内的 .apk 文件，阻止任何路径穿越和写操作。
 */
class UpdateApkProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = MIME_APK

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val file = resolve(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols, 1)
        val row = Array<Any?>(cols.size) { i ->
            when (cols[i]) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        cursor.addRow(row)
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("只允许只读访问")
        val file = resolve(uri)
        if (!file.isFile) throw FileNotFoundException("安装包不存在")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()

    private fun resolve(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException("上下文不可用")
        val root = UpdateDownloadCache.root(ctx).canonicalFile
        val segments = uri.pathSegments
        if (segments.size != 2 || !segments[1].endsWith(".apk", ignoreCase = true)) {
            throw SecurityException("非法的安装包路径")
        }
        val target = File(File(root, segments[0]), segments[1]).canonicalFile
        if (!target.path.startsWith(root.path + File.separator)) {
            throw SecurityException("拒绝越界路径访问")
        }
        return target
    }

    companion object {
        const val MIME_APK = "application/vnd.android.package-archive"

        fun uriFor(context: Context, apkFile: File): Uri {
            val root = UpdateDownloadCache.root(context).canonicalFile
            val target = apkFile.canonicalFile
            val parent = target.parentFile
            require(
                parent != null &&
                    parent.parentFile == root &&
                    target.name.endsWith(".apk", ignoreCase = true),
            ) {
                "安装包不在受控缓存目录中"
            }
            return Uri.Builder()
                .scheme("content")
                .authority("${context.packageName}.update-apks")
                .appendPath(parent.name)
                .appendPath(target.name)
                .build()
        }
    }
}
