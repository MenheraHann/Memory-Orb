package com.wultonhan.memory

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.Toast

/** The user may grant either or both specific trees. A DCIM-wide grant is never retained. */
class PhoneInboxActivity : Activity() {
    private val phoneOnly get() = intent.getBooleanExtra("phone_only", false)
    private val album get() = (application as MemoryApplication).album
    private var selecting: InboxFolder? = null
    private var changed = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        changed = state?.getBoolean("changed") == true
        selecting = InboxFolder.entries.find { it.name == state?.getString("source") }
        if (selecting == null) {
            if (phoneOnly) select(InboxFolder.PHONE) else sources()
        }
    }

    private fun sources() {
        val folders = InboxFolder.entries
        val modes = try { PhoneInbox.modes(this) } catch (_: Exception) { emptyMap() }
        val video = PhoneInbox.includesVideos(this)
        val toggle = if (video) "自动同步照片和视频  ·  改为只收照片" else "自动同步仅限照片  ·  加入视频"
        val actions = listOf("从 PICO 相册选择照片") + folders.map { folder ->
            val mode = modes[folder] ?: InboxMode.ERROR
            val action = if (mode == InboxMode.ACTIVE) "暂停同步" else mode.button
            "${folder.label}  ·  $action\n${folder.path}"
        } + listOf(toggle,"手动选择视频")
        AlertDialog.Builder(this)
            .setTitle("添加照片或设置同步目录")
            .railItems(actions) { _, index ->
                val folder = folders.getOrNull(index - 1)
                when {
                    index == folders.size + 1 -> {
                        PhoneInbox.setVideoSync(this,!video)
                        changed = true
                        sources()
                    }
                    folder == null -> {
                        if (album.importing) {
                            Toast.makeText(this, "相册更新中，请稍后重试", Toast.LENGTH_SHORT).show()
                            sources()
                        } else {
                            album.pick(this, photos = index == 0)
                            leave()
                        }
                    }
                    modes[folder] == InboxMode.ACTIVE -> change(folder, false)
                    modes[folder] == InboxMode.PAUSED -> change(folder, true)
                    else -> select(folder)
                }
            }
            .setOnCancelListener { leave() }
            .setPositiveButton("完成") { _, _ -> leave() }
            .showRailActions()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("source", selecting?.name)
        outState.putBoolean("changed", changed)
        super.onSaveInstanceState(outState)
    }

    @Suppress("DEPRECATION")
    private fun select(folder: InboxFolder) {
        selecting = folder
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI, PhoneInbox.initial(folder))
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION), 1)
        } catch (_: RuntimeException) {
            selecting = null
            inform("此系统无法选择文件夹，请手动选择照片或视频")
        }
    }

    @Deprecated("Platform activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val folder = selecting
        selecting = null
        if (requestCode != 1 || resultCode != RESULT_OK || folder == null) {
            if (phoneOnly) {
                album.tell("未开启自动接收 · 长按载入可重新授权")
                leave()
            } else sources()
            return
        }
        val tree = PhoneInbox.tree(folder)
        if (data?.data != tree) return inform("请选择 ${folder.path} 文件夹")
        try {
            contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: RuntimeException) {
            return inform("未能保留读取授权，请重新选择文件夹")
        }
        change(folder, true)
    }

    private fun inform(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        sources()
    }

    private fun change(folder: InboxFolder, active: Boolean) {
        PhoneInbox.setActive(this, folder, active)
        changed = true
        if (phoneOnly) {
            album.tell("手机照片自动接收已开启")
            return leave()
        }
        inform(folder.label + if (active) "同步已开启，点完成后添加到时间轨道" else "同步已暂停")
    }

    private fun leave() {
        if (changed) album.inboxChanged()
        finish()
    }
}
