package nl.bert.faceid

import android.app.AlertDialog
import android.net.Uri
import android.text.InputType
import android.widget.EditText
import android.widget.ImageView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class PeopleDialogs(
    private val activity: AppCompatActivity,
    private val store: PeopleStore,
    private val notify: (String) -> Unit,
    private val reload: () -> Unit
) {
    private val export = activity.registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri -> uri?.let { password(it, true) } }
    private val importDocument = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) {
        uri -> uri?.let { password(it, false) }
    }

    private fun dialog() = AlertDialog.Builder(activity, R.style.DarkDialog)
        .setNegativeButton(R.string.btn_cancel, null)

    private fun <T> io(error: Int = R.string.storage_error, operation: () -> T, done: (T) -> Unit) {
        activity.lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) { operation() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("FaceID", "People operation failed: ${e.javaClass.simpleName}")
                notify(activity.getString(error))
                return@launch
            }
            done(result)
        }
    }

    fun show() {
        io(operation = { store.personNames() }) { names ->
            if (names.isEmpty()) notify(activity.getString(R.string.people_empty))
            else dialog().setTitle(activity.getString(R.string.people_title) + " (${names.size})")
                .setItems(names.toTypedArray()) { _, index -> person(names[index]) }.show()
        }
    }

    private fun person(name: String) {
        val actions = arrayOf(R.string.photos, R.string.rename, R.string.delete_yes)
        dialog().setTitle(name).setItems(actions.map { activity.getString(it) }.toTypedArray()) { _, index ->
            when (actions[index]) {
                R.string.photos -> photos(name)
                R.string.rename -> {
                    val input = EditText(activity).apply { setText(name); selectAll() }
                    dialog().setTitle(R.string.rename).setView(input)
                        .setPositiveButton(R.string.name_save) { _, _ ->
                            val newName = store.sanitiseName(input.text.toString())
                            change { store.renamePerson(name, newName) }
                        }.show()
                }
                R.string.delete_yes -> dialog().setTitle(activity.getString(R.string.delete_confirm, name))
                    .setPositiveButton(R.string.delete_yes) { _, _ -> change { store.deletePerson(name) } }.show()
            }
        }.show()
    }

    private fun change(operation: () -> Boolean) {
        io(operation = operation) { ok ->
            if (ok) reload() else notify(activity.getString(R.string.storage_error))
        }
    }

    private fun photos(name: String) {
        io(operation = { store.photoIds(name) }) { ids ->
            val labels = Array(ids.size) { activity.getString(R.string.photo_number, it + 1) }
            dialog().setTitle(name).setItems(labels) { _, index ->
                val id = ids[index]
                io(operation = { store.readPhoto(name, id) }) { bitmap ->
                    val image = ImageView(activity).apply {
                        adjustViewBounds = true
                        setImageBitmap(bitmap)
                        contentDescription = labels[index]
                    }
                    dialog().setTitle(name).setView(image)
                        .setPositiveButton(R.string.delete_yes) { _, _ ->
                            dialog().setTitle(if (ids.size == 1) R.string.remove_last else R.string.remove_photo)
                                .setPositiveButton(R.string.delete_yes) { _, _ ->
                                    change { store.deletePhoto(name, id) }
                                }.show()
                        }.show()
                }
            }.show()
        }
    }

    fun exportBackup() = export.launch("FaceID-${System.currentTimeMillis()}.backup")
    fun importBackup() = importDocument.launch(arrayOf("*/*"))

    private fun password(uri: Uri, writing: Boolean) {
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
        }
        val prompt = dialog().setTitle(R.string.backup_password).setMessage(R.string.password_hint)
            .setView(input).setPositiveButton(R.string.btn_ok, null).show()
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (input.length() < 12 || input.text.isBlank()) {
                input.error = activity.getString(R.string.password_hint)
                return@setOnClickListener
            }
            val pass = CharArray(input.length())
            input.text.getChars(0, pass.size, pass, 0)
            input.text.clear()
            prompt.dismiss()
            io(R.string.backup_error, {
                try {
                    val resolver = activity.contentResolver
                    if (writing) checkNotNull(resolver.openOutputStream(uri, "wt")).use {
                        store.exportBackup(it, pass)
                    } else checkNotNull(resolver.openInputStream(uri)).use {
                        store.importBackup(it, pass)
                    }
                } finally {
                    pass.fill('\u0000')
                }
            }) {
                notify(activity.getString(R.string.backup_success))
                if (!writing) reload()
            }
        }
    }
}
