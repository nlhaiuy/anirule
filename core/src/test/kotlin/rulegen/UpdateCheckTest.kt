package rulegen

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UpdateCheckTest {
    private fun json(tag: String, asset: String, url: String = "https://example.com/a.apk") =
        """{"tag_name":"$tag","assets":[{"name":"$asset","browser_download_url":"$url","size":123}]}"""

    @Test fun parsesRelease() = assertEquals(
        UpdateCheck.Release(42, "https://example.com/a.apk", 123), UpdateCheck.parse(json("v42", "a.apk")),
    )

    @Test fun rejectsUnusableResponses() {
        assertNull(UpdateCheck.parse(json("beta", "a.apk")))
        assertNull(UpdateCheck.parse(json("v42", "a.zip")))
        assertNull(UpdateCheck.parse(json("v42", "a.apk", "http://example.com/a.apk")))
        assertNull(UpdateCheck.parse("""{"message":"Not Found"}"""))
        assertNull(UpdateCheck.parse("<html>"))
    }
}
