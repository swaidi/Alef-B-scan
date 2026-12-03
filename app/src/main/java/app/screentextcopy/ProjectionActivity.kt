package app.screentextcopy

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast

/**
 * Fallback capture without the accessibility service.
 * Android asks for screen-capture consent each time; choose "Entire screen".
 */
class ProjectionActivity : Activity() {

    companion object {
        private const val REQUEST_CAPTURE = 7
    }

    private var askedAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        askedAt = SystemClock.elapsedRealtime()
        val manager = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CAPTURE) return
        val waited = SystemClock.elapsedRealtime() - askedAt
        if (resultCode != RESULT_OK || data == null) {
            AppLog.i("screen-capture permission: refused after $waited ms")
            finish()
            return
        }

        AppLog.i("screen-capture permission: allowed after $waited ms")
        val capturing = SystemClock.elapsedRealtime()
        CaptureHolder.onProjectionResult = { bitmap ->
            AppLog.i("screen capture: ${if (bitmap != null) "done" else "failed"} in ${SystemClock.elapsedRealtime() - capturing} ms")
            CaptureHolder.onProjectionResult = null
            if (bitmap != null) {
                CaptureHolder.bitmap = bitmap
                CaptureHolder.directWords = emptyList()
                startActivity(
                    Intent(this, CaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                )
            } else {
                Toast.makeText(this, R.string.msg_screenshot_failed, Toast.LENGTH_SHORT).show()
            }
            finish()
            overridePendingTransition(0, 0)
        }

        val service = Intent(this, ProjectionCaptureService::class.java)
            .putExtra(ProjectionCaptureService.EXTRA_CODE, resultCode)
            .putExtra(ProjectionCaptureService.EXTRA_DATA, data)
        startForegroundService(service)
    }
}
