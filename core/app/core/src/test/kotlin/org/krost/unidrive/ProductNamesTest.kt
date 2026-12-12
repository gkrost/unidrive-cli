package org.krost.unidrive

import kotlin.test.Test
import kotlin.test.assertEquals

/** #1480: the product names come from core/gradle.properties, the one place a later rename edits. */
class ProductNamesTest {
    @Test
    fun `the product name is Universal Drive`() = assertEquals("Universal Drive", ProductNames.PRODUCT_NAME)

    @Test
    fun `the site stays on its domain`() = assertEquals("https://unidrive.krost.org", ProductNames.SITE_URL)
}
