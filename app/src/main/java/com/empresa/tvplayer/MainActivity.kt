package com.empresa.tvplayer

import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var imageView: ImageView
    private lateinit var statusText: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val networkExecutor = Executors.newSingleThreadExecutor()

    private var cachedFiles: List<File> = emptyList()
    private var currentIndex = 0
    private var slideDurationMs = 10_000L

    // Altere para a URL do seu deploy na Vercel ou servidor interno
    private val defaultServerUrl = "https://tv-signage-server.vercel.app/"

    private val syncRunnable = object : Runnable {
        override fun run() {
            syncPlaylistFromServer()
            handler.postDelayed(this, 30_000L) // Verifica novas imagens a cada 30 segundos
        }
    }

    private val slideshowRunnable = object : Runnable {
        override fun run() {
            showNextSlide()
            handler.postDelayed(this, slideDurationMs)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Impede a TV / Fire Stick de entrar em descanso de tela
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUI()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        imageView = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
        }

        statusText = TextView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            setTextColor(Color.WHITE)
            textSize = 18f
            text = "Conectando ao servidor...\n(Pressione OK ou Menu no controle para alterar a URL)"
            gravity = Gravity.CENTER
        }

        root.addView(imageView)
        root.addView(statusText)
        setContentView(root)

        loadLocalCache()
        handler.post(syncRunnable)
        handler.post(slideshowRunnable)
    }

    private fun getServerUrl(): String {
        val prefs = getSharedPreferences("tv_config", Context.MODE_PRIVATE)
        return prefs.getString("server_url", defaultServerUrl) ?: defaultServerUrl
    }

    private fun saveServerUrl(url: String) {
        val cleanUrl = url.trim().removeSuffix("/")
        getSharedPreferences("tv_config", Context.MODE_PRIVATE)
            .edit()
            .putString("server_url", cleanUrl)
            .apply()
        syncPlaylistFromServer()
    }

    private fun getSlidesCacheDir(): File {
        val dir = File(cacheDir, "slides")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun loadLocalCache() {
        val files = getSlidesCacheDir().listFiles()?.sortedBy { it.name } ?: emptyList()
        cachedFiles = files
        if (cachedFiles.isNotEmpty()) {
            statusText.visibility = View.GONE
        }
    }

    private fun syncPlaylistFromServer() {
        val baseUrl = getServerUrl()
        networkExecutor.execute {
            try {
                val url = URL("$baseUrl/api/playlist")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    requestMethod = "GET"
                }

                if (conn.responseCode == 200) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(body)
                    val durationSec = json.optLong("slideDurationSeconds", 10L)
                    slideDurationMs = durationSec * 1000L

                    val slidesArray = json.getJSONArray("slides")
                    val cacheDir = getSlidesCacheDir()
                    val validNames = mutableSetOf<String>()

                    for (i in 0 until slidesArray.length()) {
                        val item = slidesArray.getJSONObject(i)
                        val filename = item.getString("filename")
                        val imageUrl = item.getString("url")
                        validNames.add(filename)

                        val targetFile = File(cacheDir, filename)
                        if (!targetFile.exists() || targetFile.length() == 0L) {
                            downloadFile(imageUrl, targetFile)
                        }
                    }

                    // Remove imagens excluídas no servidor
                    cacheDir.listFiles()?.forEach { file ->
                        if (file.name !in validNames) {
                            file.delete()
                        }
                    }

                    handler.post {
                        loadLocalCache()
                        if (cachedFiles.isEmpty()) {
                            statusText.text = "Nenhuma imagem encontrada em:\n$baseUrl\n\n(Pressione OK para configurar)"
                            statusText.visibility = View.VISIBLE
                        } else if (imageView.drawable == null) {
                            showNextSlide()
                        }
                    }
                }
            } catch (e: Exception) {
                handler.post {
                    if (cachedFiles.isEmpty()) {
                        statusText.text = "Sem conexão com:\n$baseUrl\n\n(Pressione OK no controle para alterar URL)"
                        statusText.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun downloadFile(fileUrl: String, destination: File) {
        val conn = (URL(fileUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10000
            readTimeout = 15000
        }
        conn.inputStream.use { input ->
            FileOutputStream(destination).use { output ->
                input.copyTo(output)
            }
        }
    }

    private fun showNextSlide() {
        if (cachedFiles.isEmpty()) return
        if (currentIndex >= cachedFiles.size) currentIndex = 0

        val file = cachedFiles[currentIndex]
        val bitmap = decodeSampledBitmap(file, 1920, 1080)
        if (bitmap != null) {
            statusText.visibility = View.GONE
            imageView.setImageBitmap(bitmap)
        }
        currentIndex = (currentIndex + 1) % cachedFiles.size
    }

    // Evita estouro de memória (OOM) caso subam imagens 4K/8K muito pesadas
    private fun decodeSampledBitmap(file: File, reqWidth: Int, reqHeight: Int): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)

        var inSampleSize = 1
        if (options.outHeight > reqHeight || options.outWidth > reqWidth) {
            val halfHeight = options.outHeight / 2
            val halfWidth = options.outWidth / 2
            while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                inSampleSize *= 2
            }
        }

        val decodeOptions = BitmapFactory.Options().apply { this.inSampleSize = inSampleSize }
        return BitmapFactory.decodeFile(file.absolutePath, decodeOptions)
    }

    // Controle remoto do Fire Stick: OK/Menu abre configuração; Direita avança slide
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MENU -> {
                openConfigDialog()
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                showNextSlide()
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun openConfigDialog() {
        val input = EditText(this).apply {
            setText(getServerUrl())
            hint = "http://192.168.1.50:3000 ou https://..."
            setSingleLine()
        }

        AlertDialog.Builder(this)
            .setTitle("URL do Servidor de Imagens")
            .setMessage("Informe o endereço base do servidor Next.js:")
            .setView(input)
            .setPositiveButton("Salvar") { _, _ ->
                saveServerUrl(input.text.toString())
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUI() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(syncRunnable)
        handler.removeCallbacks(slideshowRunnable)
        networkExecutor.shutdown()
    }
}