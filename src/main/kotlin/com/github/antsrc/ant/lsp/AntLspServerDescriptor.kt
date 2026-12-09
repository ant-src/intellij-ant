package com.github.antsrc.ant.lsp

import com.github.antsrc.ant.AntFileType
import com.github.antsrc.ant.settings.AntExecutable
import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspServer
import com.intellij.platform.lsp.api.LspServerListener
import com.intellij.platform.lsp.api.LspServerManager
import com.intellij.platform.lsp.api.ProjectWideLspServerDescriptor
import com.intellij.platform.lsp.api.customization.LspCommandsCustomizer
import com.intellij.platform.lsp.api.customization.LspCompletionCustomizer
import com.intellij.platform.lsp.api.customization.LspCustomization
import com.intellij.platform.lsp.api.customization.LspFormattingCustomizer
import com.intellij.platform.lsp.api.customization.LspFormattingSupport
import com.intellij.platform.lsp.api.customization.LspInlayHintCustomizer
import com.intellij.platform.lsp.api.customization.LspInlayHintDisabled
import com.intellij.platform.lsp.api.customization.LspSemanticTokensCustomizer
import org.eclipse.lsp4j.InitializeResult
import org.eclipse.lsp4j.services.LanguageServer

/**
 * How the IDE runs and talks to `ant lsp`: the command line, which files it serves, the server's
 * own documents, such as `ant:/prelude.ant` (lsp.md section 4, Definition), and what the IDE lets the server
 * do on top of the defaults: format a file although the plugin has an indentation model of its
 * own, and color its semantic tokens.
 */
class AntLspServerDescriptor(project: Project) : ProjectWideLspServerDescriptor(project, "Ant") {
    override fun isSupportedFile(file: VirtualFile) = file.fileType == AntFileType

    override fun getLanguageId(file: VirtualFile) = "ant"

    @Throws(ExecutionException::class)
    override fun createCommandLine(): GeneralCommandLine {
        val ant = AntExecutable.find()
        if (ant == null) {
            notifyNotFound(project)
            throw ExecutionException(AntExecutable.NOT_FOUND)
        }
        return commandLine(ant.toString(), project)
    }

    override fun getFileUri(file: VirtualFile): String = AntSources.getInstance(project).uri(file) ?: super.getFileUri(file)

    /**
     * A document of the server's own is asked for the first time a location names it, as the
     * declaration file of a built-in package is. The editor's thread never waits on the server,
     * so a caller there finds only what was fetched before.
     */
    override fun findFileByUri(fileUri: String): VirtualFile? {
        if (!fileUri.startsWith(AntSources.SCHEME)) return super.findFileByUri(fileUri)
        val sources = AntSources.getInstance(project)
        sources.file(fileUri)?.let { return it }
        val text = server()?.let { AntLspRequests.source(it, fileUri) } ?: return null
        return sources.update(fileUri, text)
    }

    private fun server(): LspServer? =
        LspServerManager.getInstance(project).getServersForProvider(AntLspServerSupportProvider::class.java)
            .firstOrNull { it.descriptor === this }

    override val lsp4jServerClass: Class<out LanguageServer> get() = AntLanguageServer::class.java

    /**
     * Fetches the prelude's text once the server runs, so that Go to Declaration can open it: under
     * each name the document has had, until the server answers. The documents made for a server
     * that ran before take the text this one has, which may be another version of ant.
     */
    override val lspServerListener: LspServerListener = object : LspServerListener {
        override fun serverInitialized(params: InitializeResult) {
            ApplicationManager.getApplication().executeOnPooledThread {
                val server = server() ?: return@executeOnPooledThread
                val sources = AntSources.getInstance(project)
                val prelude = AntSources.PRELUDE.firstOrNull { uri ->
                    AntLspRequests.source(server, uri)?.also { sources.update(uri, it) } != null
                }
                for (uri in sources.uris - setOfNotNull(prelude)) {
                    AntLspRequests.source(server, uri)?.let { sources.update(uri, it) }
                }
            }
        }
    }

    override val lspCustomization: LspCustomization = object : LspCustomization() {
        override val formattingCustomizer: LspFormattingCustomizer = object : LspFormattingSupport() {
            // Reformat Code is ant fmt; the plugin's own model only indents (AntFormattingModelBuilder).
            override fun shouldFormatThisFileExclusivelyByServer(file: VirtualFile, ideCanFormatThisFileItself: Boolean, serverExplicitlyWantsToFormatThisFile: Boolean) = true
        }

        override val semanticTokensCustomizer: LspSemanticTokensCustomizer = AntSemanticTokensSupport()
        // The server's inlay hints (inferred types, parameter names) are not shown: too busy for Ant code.
        override val inlayHintCustomizer: LspInlayHintCustomizer = LspInlayHintDisabled
        override val completionCustomizer: LspCompletionCustomizer = AntCompletionSupport()
        // The code lenses' commands run and debug tests (AntCommandsSupport).
        override val commandsCustomizer: LspCommandsCustomizer = AntCommandsSupport()
    }

    /** Once per project, until the settings change: the server is started again for every file opened. */
    private fun notifyNotFound(project: Project) {
        if (project.getUserData(NOTIFIED) == true) return
        project.putUserData(NOTIFIED, true)
        NotificationGroupManager.getInstance().getNotificationGroup("Ant")
            .createNotification(
                "Ant executable not found",
                "Set its path in Settings | Languages & Frameworks | Ant, or install it with: go install ant-lang.org/cmd/ant@latest",
                NotificationType.ERROR,
            )
            .addAction(NotificationAction.createSimpleExpiring("Open settings") {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, "Ant")
            })
            .notify(project)
    }

    companion object {
        /** Whether the project was told that ant is missing. */
        val NOTIFIED = com.intellij.openapi.util.Key.create<Boolean>("ant.executable.notified")

        /** `ant lsp` in the project's directory, when there is one on disk (a test project may have none). */
        fun commandLine(ant: String, project: Project): GeneralCommandLine =
            GeneralCommandLine(ant, "lsp")
                .withWorkDirectory(project.basePath?.takeIf { java.io.File(it).isDirectory })
                .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
    }
}
