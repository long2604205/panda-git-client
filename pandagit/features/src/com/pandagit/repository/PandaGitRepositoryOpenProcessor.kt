// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.repository

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.projectImport.ProjectOpenProcessor
import java.nio.file.Files
import java.nio.file.Path

/**
 * Refuses to open a folder that holds no Git repository.
 *
 * PandaGit reads a repository: a branch tree, a diff and a commit list. A plain folder would open into an empty window
 * with no repository attached, and the user would have no way to tell whether the folder is wrong or the product is
 * broken.
 *
 * The check lives in an open processor, not in the panel of the recent projects, because a project can be opened from
 * several places: the Welcome screen, File | Open, a drop of a folder onto the window, or the command line. The panel
 * covers only one of them.
 *
 * The processor is registered with `order="first"`, so the platform asks it before every other processor, and
 * `canOpenProject` answers `true` for every directory. That is deliberate: the platform picks the first processor that
 * answers `true`, and a `false` here would only let it reach the plain-folder processor. The refusal happens in
 * [openProjectAsync], where the open itself would run, so the warning is the last word and no project is created.
 */
internal class PandaGitRepositoryOpenProcessor : ProjectOpenProcessor() {
  override val name: String
    get() = PandaGitRepositoryBundle.message("repository.open.processor.name")

  override fun canOpenProject(file: VirtualFile): Boolean = file.isDirectory

  override fun isProjectFile(file: VirtualFile): Boolean = false

  /**
   * Makes the platform ask this processor before it reaches the plain-folder one.
   *
   * `ProjectUtil.openOrImportAsync` walks the extension list twice. The first walk takes only the processors that report
   * themselves strong, and stops at the first one whose `canOpenProject` answers true. A processor that answers `false`
   * here is skipped by that walk, and the second walk then offers the folder to the platform processor, which builds a
   * project for any directory. Reporting `true` puts this processor first, so the refusal in [openProjectAsync] is
   * reached before any project is built.
   *
   * A strong holder normally means a project file such as a Gradle build, and is used only for the order. The open
   * itself still goes through [openProjectAsync], where a folder with a repository is handed to the platform processor.
   */
  override val isStrongProjectInfoHolder: Boolean
    get() = true

  /**
   * Answers the "open as project" question.
   *
   * `OpenFileAction` asks this before it opens a directory, and it does not call [openProjectAsync]. The refusal
   * therefore has to happen here, or the platform lets the plain-folder processor build the project.
   *
   * The answer is `CANCEL` for a folder without a repository, after the warning. For a folder that holds one, the
   * question goes to the platform processor, so the user still sees the standard choice.
   */
  override fun askConfirmationForOpeningProject(file: VirtualFile, project: Project?): Int {
    if (isGitRepository(Path.of(file.path))) {
      return com.intellij.platform.PlatformProjectOpenProcessor.getInstance()
        .askConfirmationForOpeningProject(file, project)
    }
    showWarning(file)
    return Messages.CANCEL
  }

  override suspend fun openProjectAsync(
    virtualFile: VirtualFile,
    projectOpenOptions: ProjectOpenOptions,
  ): Project? {
    if (isGitRepository(Path.of(virtualFile.path))) {
      // The repository is there, so the open continues through the processor that builds a project. This class answers
      // `canOpenProject` for every folder, so the platform would never reach that processor on its own.
      return com.intellij.platform.PlatformProjectOpenProcessor.getInstance()
        .openProjectAsync(virtualFile, projectOpenOptions)
    }
    showWarning(virtualFile)
    return null
  }

  /** Shows the warning, and waits for the user to dismiss it. */
  private fun showWarning(file: VirtualFile) {
    val title = PandaGitRepositoryBundle.message("repository.dialog.not.a.repository.title")
    val message = PandaGitRepositoryBundle.message("repository.dialog.not.a.repository.message")
    val app = ApplicationManager.getApplication()
    if (app.isDispatchThread) {
      Messages.showWarningDialog(message, title)
    }
    else {
      app.invokeAndWait {
        Messages.showWarningDialog(message, title)
      }
    }
  }

  /**
   * Whether [path] holds a Git repository.
   *
   * The walk goes up from the folder, because a nested folder belongs to the repository above it. A `.git` directory
   * marks a normal clone, and a `.git` file marks a worktree or a submodule. Both are accepted.
   */
  private fun isGitRepository(path: Path): Boolean {
    var candidate = path.toAbsolutePath().normalize()
    if (!Files.isDirectory(candidate)) {
      return false
    }
    while (true) {
      val dotGit = candidate.resolve(".git")
      if (Files.isDirectory(dotGit) || Files.isRegularFile(dotGit)) {
        return true
      }
      candidate = candidate.parent ?: return false
    }
  }
}
