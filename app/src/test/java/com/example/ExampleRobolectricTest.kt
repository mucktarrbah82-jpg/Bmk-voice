package com.example

import android.content.Context
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("BMK Voice", appName)
  }

  @Test
  fun `main activity binds required ids and labels`() {
    val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()

    val txtTitle = activity.findViewById<TextView>(R.id.txtTitle)
    val txtStatus = activity.findViewById<TextView>(R.id.txtStatus)
    val btnBluetooth = activity.findViewById<Button>(R.id.btnBluetooth)
    val btnLive = activity.findViewById<Button>(R.id.btnLive)
    val btnRecord = activity.findViewById<Button>(R.id.btnRecord)

    assertNotNull(txtTitle)
    assertNotNull(txtStatus)
    assertNotNull(btnBluetooth)
    assertNotNull(btnLive)
    assertNotNull(btnRecord)

    assertEquals("BMK VOICE", txtTitle.text.toString())
    assertEquals("LIVE MIC", btnLive.text.toString())
    assertEquals("RECORD VOICE", btnRecord.text.toString())
  }
}
