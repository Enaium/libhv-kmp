package cn.enaium.hv.samples.jvm

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import cn.enaium.hv.samples.Samples
import java.util.concurrent.Executors

/**
 * Runs the shared libhv-kmp samples on ART and shows their output.
 *
 * `:samples`' android variant pulls in `libhv-kmp`'s android variant, which
 * carries `libhv_jni.so` for all four ABIs (via libhv-kmp-android-jvm).
 */
class MainActivity : Activity() {

    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var destroyed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val output = TextView(this).apply {
            textSize = 12f
            setTextIsSelectable(true)
        }
        val runButton = Button(this).apply { text = "Run samples" }
        val scroll = ScrollView(this).apply { addView(output) }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(runButton)
            addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(layout)

        runButton.setOnClickListener {
            runButton.isEnabled = false
            output.text = ""
            executor.execute {
                val buffer = StringBuilder()
                val log: (String) -> Unit = { line ->
                    synchronized(buffer) { buffer.append(line).append('\n') }
                }
                try {
                    Samples.runAll(log)
                } catch (t: Throwable) {
                    log("samples failed: $t")
                }
                runOnUiThread {
                    if (!destroyed && !isDestroyed) {
                        output.text = buffer.toString()
                        runButton.isEnabled = true
                    }
                }
            }
        }
        if (savedInstanceState == null) {
            runButton.performClick()
        }
    }

    override fun onDestroy() {
        destroyed = true
        executor.shutdownNow()
        super.onDestroy()
    }
}
