package com.bytedance.tools.codelocator.compose

import com.bytedance.tools.codelocator.model.WView
import com.bytedance.tools.codelocator.utils.NotificationUtils
import com.bytedance.tools.codelocator.utils.ResUtils
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.kotlin.psi.KtFile

object ComposeNavigation {
    @JvmStatic
    fun canNavigate(view: WView?): Boolean = view?.composeSource != null

    @JvmStatic
    fun navigate(project: Project, view: WView?) {
        val source = view?.composeSource ?: return
        DumbService.getInstance(project).runWhenSmart {
            if (project.isDisposed) return@runWhenSmart
            val file = FilenameIndex.getFilesByName(project, source.file, GlobalSearchScope.projectScope(project))
                .filterIsInstance<KtFile>()
                .singleOrNull {
                    if (source.packageHash == -1) it.packageFqName.isRoot
                    else kotlin.math.abs(it.packageFqName.asString().hashCode()) == source.packageHash
                }

            if (file == null) {
                NotificationUtils.showNotifyInfoShort(project, ResUtils.getString("compose_source_missing", source.file), 5000)
                return@runWhenSmart
            }
            val descriptor = if (source.offset in 0 until file.textLength) {
                OpenFileDescriptor(project, file.virtualFile, source.offset)
            } else {
                OpenFileDescriptor(project, file.virtualFile, source.line.coerceAtLeast(0), 0)
            }
            descriptor.navigate(true)
        }
    }
}
