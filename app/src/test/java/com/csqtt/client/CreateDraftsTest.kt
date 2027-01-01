package com.csqtt.client

import com.csqtt.client.ui.server.CreateDrafts
import com.csqtt.client.ui.shell.SecretDrafts
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Создать новый» changed to another VPS in its first field (the operator, 2027-01-01): the passwords go with the form. */
class CreateDraftsTest {
    @After
    fun nothingLeft() = listOf(1, 2, 12).forEach(CreateDrafts::clear)

    @Test
    fun `the passwords of a form changed to another VPS are its own still, over what stood there`() {
        CreateDrafts.ensure(1)
        SecretDrafts.type(CreateDrafts.key(1, CreateDrafts.MAIN), "TypedByTheUser16")
        SecretDrafts.type(CreateDrafts.key(1, CreateDrafts.EDITED), "1")
        // one that failed on the other VPS, and a VPS whose number starts alike
        CreateDrafts.ensure(2)
        CreateDrafts.ensure(12)
        val twelfth = SecretDrafts[CreateDrafts.key(12, CreateDrafts.MAIN)]
        CreateDrafts.move(1, 2)
        assertEquals("TypedByTheUser16", CreateDrafts.credentials(2)?.mainPassword)
        assertTrue(CreateDrafts.edited(2))
        assertEquals("nothing of it stays behind", null, SecretDrafts.typed(CreateDrafts.key(1, CreateDrafts.MAIN)))
        assertFalse(CreateDrafts.edited(1))
        assertEquals(twelfth, SecretDrafts[CreateDrafts.key(12, CreateDrafts.MAIN)])
        // and back again
        CreateDrafts.move(2, 1)
        assertEquals("TypedByTheUser16", CreateDrafts.credentials(1)?.mainPassword)
        assertNotNull(CreateDrafts.credentials(12))
    }
}
