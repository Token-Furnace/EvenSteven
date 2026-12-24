package org.evensteven.phone.ui.messages

import org.evensteven.phone.ui.sms.SmsRoleAction
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * #1103 ongoing leg: the lost-SMS-role notice model and its words.
 *
 * Pure decision ([smsRoleLostNoticeShown]) first: role-lost state produces the
 * notice, role-held and release/observation-failure show none, dismiss hides
 * it, no accounts hides it. The words exist in every advertised locale.
 */
class SmsRoleLostNoticeTest {

    @Test
    fun roleLostWithAccountsProducesTheNotice() {
        assertTrue(smsRoleLostNoticeShown(SmsRoleAction.REQUEST_SMS, accountsExist = true, dismissed = false))
        assertTrue(
            smsRoleLostNoticeShown(SmsRoleAction.OPEN_DEFAULT_APPS_SETTINGS, accountsExist = true, dismissed = false)
        )
    }

    @Test
    fun roleHeldShowsNoNotice() {
        assertFalse(smsRoleLostNoticeShown(SmsRoleAction.ALREADY_HELD, accountsExist = true, dismissed = false))
    }

    @Test
    fun releaseAndObservationFailureStayHidden() {
        assertFalse(smsRoleLostNoticeShown(SmsRoleAction.UNAVAILABLE, accountsExist = true, dismissed = false))
    }

    @Test
    fun dismissedNoticeStaysHidden() {
        assertFalse(smsRoleLostNoticeShown(SmsRoleAction.REQUEST_SMS, accountsExist = true, dismissed = true))
    }

    @Test
    fun noAccountsNoNotice() {
        assertFalse(smsRoleLostNoticeShown(SmsRoleAction.REQUEST_SMS, accountsExist = false, dismissed = false))
    }

    @Test
    fun everyAdvertisedLocaleHasTheNoticeWords() {
        val main = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        val dirs = File(main, "res").listFiles { f -> f.name.startsWith("values") && File(f, "strings.xml").isFile }!!
        assertTrue("found ${dirs.size} locales", dirs.size >= 19)
        for (dir in dirs) {
            val strings = strings(dir)
            for (name in listOf("sms_role_lost_notice_title", "sms_role_lost_notice_body")) {
                assertTrue("${dir.name} missing $name", strings.containsKey(name))
                assertFalse("${dir.name}/$name empty", strings.getValue(name).isBlank())
            }
        }
    }

    private fun strings(dir: File): Map<String, String> {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(dir, "strings.xml")).getElementsByTagName("string")
        return (0 until nodes.length).associate {
            nodes.item(it).attributes.getNamedItem("name").nodeValue to nodes.item(it).textContent
        }
    }
}
