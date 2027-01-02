package jp.nuits.echomuse.service

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class HomeEntryManifestTest {
    private val application = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File("src/main/AndroidManifest.xml")).documentElement
        .getElementsByTagName("application").item(0) as Element

    private fun Element.all(tag: String) = getElementsByTagName(tag).let { l -> (0 until l.length).map { l.item(it) as Element } }
    private fun Element.name() = getAttribute("android:name")
    private fun Element.categories() = all("category").map { it.name() }.toSet()

    @Test fun theHomeEntryShipsDisabledAndOpensTheMainScreen() {
        val alias = application.all("activity-alias").single()
        assertEquals(HomeEntry.ALIAS, "jp.nuits.echomuse" + alias.name())
        assertEquals("false", alias.getAttribute("android:enabled"))
        assertEquals("true", alias.getAttribute("android:exported"))
        assertEquals(".ui.MainActivity", alias.getAttribute("android:targetActivity"))
        assertEquals(setOf("android.intent.category.HOME", "android.intent.category.DEFAULT"), alias.categories())
    }

    @Test fun noEnabledActivityOffersItselfAsHome() {
        for (activity in application.all("activity")) {
            assertFalse(activity.name(), "android.intent.category.HOME" in activity.categories())
        }
    }
}
