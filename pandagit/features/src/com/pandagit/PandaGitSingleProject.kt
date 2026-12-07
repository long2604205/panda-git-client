// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.util.Alarm
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps one project of PandaGit open at a time.
 *
 * PandaGit reads one repository, and every open project holds its own VFS, root model, and cache. Two open projects
 * therefore cost the memory of two repositories, although only the one in front is in use. This class closes the other
 * projects after a new one is open, so the process carries the memory of the focused repository alone.
 *
 * The close is deferred: a startup activity runs while the new frame is still being built, and a close at that moment
 * would race with the frame allocation. The delay lets the new project finish, and it gives the platform a chance to
 * close the previous project itself, which is what it does when a user opens a project in the same window.
 *
 * A project that must stay is left alone: the default project of the platform and the welcome project are not
 * repositories.
 */
internal object PandaGitSingleProject {
  private val LOG: Logger = Logger.getInstance(PandaGitSingleProject::class.java)

  /** How long to wait before the close, so the new project finishes its own open first. */
  private const val CLOSE_DELAY_MILLIS: Long = 1_500

  /** Guards the close, so two close requests cannot run at the same time. */
  private val CLOSING = AtomicBoolean(false)

  /**
   * Closes every open project except [keep], after [keep] has finished opening.
   *
   * The call is safe to repeat: a second call finds the other projects closed already, and it does nothing. The close
   * runs on the event dispatch thread, where a window can close. A failure in one project is logged and never stops the
   * close of the others.
   */
  fun closeOtherProjects(keep: Project) {
    if (keep.isDisposed) {
      return
    }
    Alarm(Alarm.ThreadToUse.SWING_THREAD, keep).addRequest(Runnable {
      if (keep.isDisposed) {
        return@Runnable
      }
      val others = ProjectManager.getInstance().openProjects.filter { other ->
        other !== keep && !other.isDisposed && !isServiceProject(other)
      }
      if (others.isEmpty() || !CLOSING.compareAndSet(false, true)) {
        return@Runnable
      }
      try {
        for (other in others) {
          runCatching {
            LOG.info("PandaGit closes project '${other.name}' to keep one repository in memory")
            ProjectManager.getInstance().closeAndDispose(other)
          }.onFailure {
            LOG.warn("PandaGit did not close project '${other.name}'", it)
          }
        }
      }
      finally {
        CLOSING.set(false)
      }
      requestHeapShrink()
    }, CLOSE_DELAY_MILLIS)
  }

  /** Whether [project] is a project of the platform itself, not a repository of the user. */
  private fun isServiceProject(project: Project): Boolean {
    return project.isDefault || project.isWelcomeProject()
  }

  /**
   * Asks the virtual machine to return the freed heap to the operating system.
   *
   * The closed project is disposed by this point, so its services and its cache are free. A collection returns that heap,
   * and the runtime of this product obeys `-XX:MaxHeapFreeRatio` on a plain `System.gc()`, so the committed heap drops
   * instead of staying at its old size. The call runs late, after the close and its pending work.
   *
   * The call is not a promise: a runtime can ignore it, and the heap then stays as it is.
   */
  private fun requestHeapShrink() {
    ApplicationManager.getApplication().invokeLater(
      {
        runCatching { System.gc() }
          .onFailure { LOG.info("PandaGit could not shrink the heap after a project close", it) }
      },
      ModalityState.any(),
    )
  }
}
