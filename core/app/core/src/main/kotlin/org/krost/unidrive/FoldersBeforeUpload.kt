package org.krost.unidrive

/** The folders to create before an upload below them; none for [Capability.ImplicitFolders], where a request per parent would only write markers. */
fun CloudProvider.foldersBeforeUpload(dirs: List<String>): List<String> = if (Capability.ImplicitFolders in capabilities()) emptyList() else dirs
