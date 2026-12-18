package com.wultonhan.memory

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.format.Formatter
import android.widget.Toast

/** External senders can only enter the explicit share confirmation flow. */
class ShareActivity : PickerActivity()

/** Keeps temporary provider grants alive until the selected original has been imported. */
open class PickerActivity : Activity() {
    companion object {
        private const val PHOTOS = "photos"
        private const val REPLACE_ID = "replaceId"
        private const val REQUEST = "request"
        private const val IN_PROGRESS = "inProgress"

        fun open(context: Context, photos: Boolean, replaceId: String? = null) {
            val intent = Intent(context, PickerActivity::class.java)
                .putExtra(PHOTOS, photos)
                .putExtra(REPLACE_ID, replaceId)
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    private enum class Phase { SELECT, CONFIRM, READ, ASK, COPY, DONE, ERROR }

    // Only the active Activity owns a dialog. Pending work survives configuration changes.
    private class Transfer {
        var phase = Phase.SELECT
        var request = 0
        var uri: Uri? = null
        var ownsSession = false
        var result: String? = null
        var bytes = -1L
        var refresh: (() -> Unit)? = null

        fun resolved(size: Long?, copying: Boolean) {
            if (phase != (if (copying) Phase.COPY else Phase.READ)) return
            bytes = size ?: -1L
            phase = when {
                size == null -> Phase.DONE
                copying -> Phase.ERROR
                else -> Phase.ASK
            }
            refresh?.invoke()
        }
    }

    private val album get() = (application as MemoryApplication).album
    private lateinit var transfer: Transfer
    private var dialog: AlertDialog? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val retained = lastNonConfigurationInstance as? Transfer
        transfer = retained ?: Transfer()
        if (retained != null) return
        if (this is ShareActivity) {
            if (state?.getBoolean(IN_PROGRESS) == true) {
                return leave("上次分享已中断，请检查 ${album.productName} 相册后再试")
            }
            val uri = runCatching { sharedUri(intent) }.getOrNull()
                ?: return leave("请从相册分享一个可读取的视频或照片")
            if (!album.beginShare()) return leave("${album.productName} 正在处理其他内容，请稍后再试")
            transfer.ownsSession = true
            transfer.uri = uri
            transfer.phase = Phase.CONFIRM
            return
        }
        transfer.ownsSession = true
        if (state == null) {
            select(intent.getBooleanExtra(PHOTOS, false))
        } else if (state.getBoolean(IN_PROGRESS)) {
            // A process restart invalidates the callback. Never repeat a copy implicitly.
            leave("上次导入已中断，请检查相册后再试")
        } else {
            transfer.request = state.getInt(REQUEST)
        }
    }

    // Do not query the provider, resolve its type or request metadata before consent.
    private fun sharedUri(input: Intent): Uri? {
        if (input.action != Intent.ACTION_SEND) return null
        val mime = input.type ?: return null
        if (!mime.matches(Regex("(image|video)/[A-Za-z0-9*.+_-]+"))) return null
        if (input.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) return null
        if (input.flags and (Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION) != 0) return null
        val clip = input.clipData
        if (clip != null && clip.itemCount != 1) return null
        val stream = input.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        if (input.hasExtra(Intent.EXTRA_STREAM) && stream == null) return null
        val uri = stream ?: clip?.getItemAt(0)?.uri ?: return null
        if (clip != null && clip.getItemAt(0).uri != uri) return null
        if (input.data != null && input.data != uri) return null
        return uri.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT && !it.authority.isNullOrBlank() }
    }

    override fun onRetainNonConfigurationInstance(): Any = transfer

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(REQUEST, transfer.request)
        outState.putBoolean(IN_PROGRESS, transfer.phase != Phase.SELECT)
        super.onSaveInstanceState(outState)
    }

    private fun select(photos: Boolean) {
        val mime = if (photos) "image/*" else "video/*"
        val collection = if (photos) MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                         else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val document = Intent(Intent.ACTION_OPEN_DOCUMENT).setType(mime).addCategory(Intent.CATEGORY_OPENABLE)
                .addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        val gallery = Intent(MediaStore.ACTION_PICK_IMAGES).setType(mime)
        val options = (if (photos) listOf(gallery,document) else listOf(document,gallery)) + listOf(
            Intent(Intent.ACTION_PICK).setDataAndType(collection, mime),
            Intent(Intent.ACTION_GET_CONTENT).setType(mime).addCategory(Intent.CATEGORY_OPENABLE)
        )
        // Resolving handlers first can hide valid system handlers under package visibility rules.
        for (option in options) {
            option.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                startActivityForResult(option, ++transfer.request)
                return
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            } catch (_: IllegalArgumentException) {
                continue
            }
        }
        leave("没有可用的选择器，请从系统相册尝试分享到 ${album.productName}")
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != transfer.request || transfer.phase != Phase.SELECT || isFinishing) return
        if (resultCode != RESULT_OK) return leave(null)
        val uri = data?.data ?: data?.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
        if (uri == null || uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank()) {
            return leave("无法读取所选原件，请从系统相册中重新选择")
        }
        transfer.uri = uri
        submit(copy = false)
    }

    private fun submit(copy: Boolean) {
        val job = transfer
        job.phase = if (copy) Phase.COPY else Phase.READ
        val handler = main
        val controller = album
        val replace = if (this is ShareActivity) null else intent.getStringExtra(REPLACE_ID)
        controller.onPicked(checkNotNull(job.uri), replace, copy) { size ->
            if (size == null) job.result = controller.notice?.text
            handler.post { job.resolved(size, copy) }
        }
        job.refresh?.invoke()
    }

    override fun onResume() {
        super.onResume()
        transfer.refresh = ::render
        render()
    }

    override fun onPause() {
        transfer.refresh = null
        super.onPause()
    }

    override fun onDestroy() {
        // A user can close the Android window from the system bar without a Back event.
        if (!isChangingConfigurations && transfer.ownsSession && transfer.phase != Phase.DONE) album.pickerExit(null)
        dialog?.dismiss()
        super.onDestroy()
    }

    private fun render() {
        if (isFinishing || isDestroyed) return
        dialog?.dismiss()
        dialog = null
        when (transfer.phase) {
            Phase.SELECT -> Unit
            Phase.CONFIRM -> {
                dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("导入到 ${album.productName}？")
                    .setMessage("允许 ${album.productName} 读取本次分享的一个文件并加入相册吗？如果需要保存副本，会另行询问。")
                    .setNegativeButton("取消") { _, _ -> leave(null) }
                    .setPositiveButton("允许导入") { _, _ -> submit(copy = false) }
                    .setOnCancelListener { leave(null) }
                    .showRailActions()
            }
            Phase.DONE -> {
                if (this is ShareActivity) {
                    Toast.makeText(this, transfer.result ?: "请回到 ${album.productName} 查看导入结果", Toast.LENGTH_LONG).show()
                }
                finish()
            }
            Phase.ERROR -> leave("未能复制原件，请重新选择")
            Phase.READ, Phase.COPY -> {
                val status = if (transfer.phase == Phase.COPY) "正在将原件保存到 ${album.productName}…" else "正在读取原件…"
                dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setMessage(status).setCancelable(false).show()
            }
            Phase.ASK -> {
                val size = if (transfer.bytes > 0) "约需 " + Formatter.formatShortFileSize(this, transfer.bytes) + " 空间"
                           else "文件大小未知，请确认头显有足够空间"
                dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("要保存一份原件吗？")
                    .setMessage("此文件无法直接长期读取。${album.productName} 可在头显内保存一份副本，$size。移除记忆球时可选择清理副本，不影响系统相册中的原件。")
                    .setNegativeButton("取消") { _, _ -> leave(null) }
                    .setPositiveButton("保存并导入") { _, _ -> submit(copy = true) }
                    .setOnCancelListener { leave(null) }
                    .showRailActions()
            }
        }
    }

    private fun leave(message: String?) {
        if (isFinishing) return
        transfer.phase = Phase.DONE
        if (transfer.ownsSession) album.pickerExit(message)
        if (this is ShareActivity && message != null) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }
}
