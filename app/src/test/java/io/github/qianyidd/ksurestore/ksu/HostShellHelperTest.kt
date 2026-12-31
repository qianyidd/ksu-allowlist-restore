package io.github.qianyidd.ksurestore.ksu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HostShellHelperTest {

    @Test
    fun parsePmListPackagesUHandlesNormalSharedAndMalformedLines() {
        val sample = """
            package:com.termux uid:10234
            package:bin.mt.plus uid:10235
            package:com.example.shared uid:1000,101000
            package:com.termux uid:99999
            not a package line
            package: uid:10200
            package:bad name uid:10201
            package:com.invalid.uid uid:abc
            package:com.neg.uid uid:-5
            
        """.trimIndent()

        val result = HostShellHelper.parsePmListPackagesU(sample)
        assertEquals(
            listOf(
                "com.termux" to 10234,
                "bin.mt.plus" to 10235,
                "com.example.shared" to 1000
            ),
            result
        )
    }

    @Test
    fun parsePackagesListFileHandlesStandardAndCommentLines() {
        val sample = """
            # comment line
            com.termux 10234 0 /data/user/0/com.termux default:targetSdkVersion=28 3003
            android 1000 0 /data/system platform:privapp:targetSdkVersion=34 none
            bin.mt.plus 10235 0 /data/user/0/bin.mt.plus default:targetSdkVersion=33
            malformed
            com.bad.uid notanint 0 /data/user/0/com.bad.uid
            com.termux 99999 0 /data/user/0/com.termux
        """.trimIndent()

        val result = HostShellHelper.parsePackagesListFile(sample)
        assertEquals(
            listOf(
                "com.termux" to 10234,
                "bin.mt.plus" to 10235
            ),
            result
        )
    }

    @Test
    fun emptyShellOutputReturnsEmptyLists() {
        assertTrue(HostShellHelper.parsePmListPackagesU("   \n").isEmpty())
        assertTrue(HostShellHelper.parsePackagesListFile("").isEmpty())
    }
}
