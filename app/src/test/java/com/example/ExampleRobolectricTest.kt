package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("PMS Ledger", appName)
  }

  @Test
  fun `uploaded html asset is packaged verbatim`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val htmlHead = context.assets.open("index_aae0703e.html").bufferedReader().use { it.readText() }
    assertEquals(true, htmlHead.contains("<title>PMS Ledger"))
  }
}
