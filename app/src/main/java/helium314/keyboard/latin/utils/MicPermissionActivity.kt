// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.utils

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.core.app.ActivityCompat

/**
 * Zomi AI Keyboard — asks for the microphone permission with the system dialog.
 *
 * An input method cannot show the permission dialog itself, so the keyboard
 * launches this tiny transparent activity when the mic is tapped without
 * the permission. The user taps Allow (or Deny) and the activity closes.
 * Next mic tap then works, or the keyboard shows where to allow it.
 */
class MicPermissionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            finish()
            return
        }
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.RECORD_AUDIO),
            REQUEST_CODE
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Microphone allowed — tap the mic to speak", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(
                this,
                "Microphone is needed for voice typing. Allow it in Settings → Apps → Zomi AI Keyboard → Permissions",
                Toast.LENGTH_LONG
            ).show()
        }
        finish()
    }

    companion object {
        private const val REQUEST_CODE = 1
    }
}
