// Copyright 2000-2026 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package com.pandagit.repository

import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

/**
 * The icons of the Repository tool window.
 *
 * The icon is loaded from the resources of this module, under a path that no other plugin claims. The bundled Atom
 * Material Icons plugin replaces the platform icon at `/icons/expui/toolwindows/repositories.svg`, so a request for the
 * platform constant draws its cyan book on the stripe while the menu keeps the platform drawing. A private path keeps
 * one icon on both, and a plugin update cannot change it.
 */
internal object PandaGitRepositoryIcons {
  /** The icon that the platform uses for a repository: a folder with two arrows. */
  @JvmField
  val Repository: Icon = IconLoader.getIcon("/pandagit/repository.svg", PandaGitRepositoryIcons::class.java)

  /** The same icon in its 20 pixel form, which the platform asks for on a high density screen. */
  @JvmField
  val Repository20: Icon = IconLoader.getIcon("/pandagit/repository@20x20.svg", PandaGitRepositoryIcons::class.java)
}
