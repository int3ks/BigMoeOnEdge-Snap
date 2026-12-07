package com.bigmoe.onedge.ui.files

import android.content.ClipData
import android.content.Context
import android.content.Intent
import com.bigmoe.onedge.core.t
import com.bigmoe.onedge.workspace.FileKinds
import java.io.File

/**
 * Shows [file] in another app: Android's "Open with" chooser (the file stays where it is, nothing is saved anew).
 * False when no app can open it.
 */
fun openWith(context: Context, file: File): Boolean = runCatching {
    val uri = androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
    val view = Intent(Intent.ACTION_VIEW).apply {
        // The type decides which apps are offered (application/pdf: the PDF viewers); Android's table for the rest.
        val known = FileKinds.mimeFor(file.name)
        val mime = if (known != "application/octet-stream") known
        else android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: known
        setDataAndType(uri, mime)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        clipData = ClipData.newRawUri(file.name, uri)
    }
    context.startActivity(Intent.createChooser(view, t("Open with")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}.isSuccess

/** A chat or workspace file: documents, pictures and media open in another app, the rest in the app's viewer. */
fun openFile(context: Context, viewModel: FileViewModel, path: String, inApp: (String) -> Unit) {
    if (FileKinds.opensExternally(path)) {
        val f = viewModel.fileFor(path)
        if (f != null && openWith(context, f)) return
    }
    inApp(path)
}
