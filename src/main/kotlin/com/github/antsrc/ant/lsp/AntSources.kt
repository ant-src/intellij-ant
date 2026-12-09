package com.github.antsrc.ant.lsp

import com.github.antsrc.ant.AntFileType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import java.util.concurrent.ConcurrentHashMap

/**
 * The documents the server has of its own, as read-only files: the prelude's source, and the
 * declaration file of a built-in package, such as `ant:/ant/image@1.d.ant`. Go to Declaration on
 * a name of one opens it (lsp.md section 4, Definition). The server sends a document's text on
 * request: the prelude's is asked for when the server starts, and a package's when a location
 * first names it.
 */
@Service(Service.Level.PROJECT)
class AntSources {
    private val files = ConcurrentHashMap<String, LightVirtualFile>()

    /** Sets a document's text; one already made, and open, keeps its identity and takes the new text. */
    fun update(uri: String, text: String): VirtualFile {
        val made = LightVirtualFile(uri.substringAfterLast('/'), AntFileType, text).also { it.isWritable = false }
        val current = files.putIfAbsent(uri, made) ?: return made
        if (current.content.toString() == text) return current
        ApplicationManager.getApplication().invokeLater {
            WriteAction.run<RuntimeException> {
                // read-only for the user, so writable only while the server's text goes in
                current.isWritable = true
                try {
                    current.setContent(null, text, true)
                } finally {
                    current.isWritable = false
                }
                FileDocumentManager.getInstance().reloadFiles(current)
            }
        }
        return current
    }

    /** The document of a URI, once the server sent its text. */
    fun file(uri: String): VirtualFile? = files[uri]

    /** The URI the server knows a document by, or null for a file that is none of its own. */
    fun uri(file: VirtualFile): String? = files.entries.firstOrNull { it.value === file }?.key

    /** The URIs of the documents made so far. */
    val uris: Set<String> get() = files.keys.toSet()

    /** The prelude's document, under the name the server answered to. */
    val prelude: VirtualFile? get() = PRELUDE.firstNotNullOfOrNull { files[it] }

    companion object {
        /** The scheme of the server's own documents. */
        const val SCHEME = "ant:"

        /**
         * The prelude document's URIs, the spec's first: a server that ships the prelude as a
         * declaration file calls it `ant:/prelude.d.ant`, so both names are asked for.
         */
        val PRELUDE = listOf("ant:/prelude.ant", "ant:/prelude.d.ant")

        fun getInstance(project: Project): AntSources = project.service()
    }
}
