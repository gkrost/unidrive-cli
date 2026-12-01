package org.krost.unidrive

/**
 * #575: the folders to create before a file is uploaded below them. None for a provider whose folders are implicit
 * ([Capability.ImplicitFolders]): the upload makes them, and a request per parent would only write markers.
 */
fun CloudProvider.foldersBeforeUpload(dirs: List<String>): List<String> = if (Capability.ImplicitFolders in capabilities()) emptyList() else dirs
