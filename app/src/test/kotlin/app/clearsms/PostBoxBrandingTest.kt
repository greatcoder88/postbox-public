package app.clearsms

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class PostBoxBrandingTest {
    @Test fun `launcher and translated app text consistently use PostBox`() {
        val res = File("src/main/res")
        val appName = File(res, "values/strings_notranslate.xml").readText()
        assertThat(appName).contains(">PostBox</string>")
        val outdated = mutableListOf<String>()
        val factory = DocumentBuilderFactory.newInstance()
        res.listFiles()!!.filter { it.isDirectory && it.name.startsWith("values") }.forEach { dir ->
            dir.listFiles()!!.filter { it.extension == "xml" }.forEach { file ->
                val document = factory.newDocumentBuilder().parse(file)
                val strings = document.getElementsByTagName("string")
                for (index in 0 until strings.length) {
                    if (strings.item(index).textContent.contains("Postbox")) outdated.add(file.path)
                }
            }
        }
        assertThat(outdated).isEmpty()
    }
}
