package com.example.ui

import android.content.Context
import android.os.Environment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.databinding.DialogZipPickerBinding
import com.example.databinding.ItemZipEntryBinding
import com.example.zip.ZipProcessor
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class InAppZipPickerDialog(
    private val context: Context,
    private val onZipSelected: (File) -> Unit,
    private val onOpenSystemPicker: () -> Unit
) {
    private val dialog = BottomSheetDialog(context, R.style.ThemeOverlay_Zip2APK_Dialog)
    private val binding = DialogZipPickerBinding.inflate(LayoutInflater.from(context))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val storageRoot: File = Environment.getExternalStorageDirectory()
    private var currentDir: File = storageRoot
    private var selectedFile: File? = null
    private var loadJob: Job? = null
    private var activeTabIndex: Int = 0

    private val adapter = ZipEntryAdapter(
        onEntryClicked = { entry ->
            if (entry.isDirectory) {
                currentDir = entry.file
                loadFolder(currentDir)
            } else {
                selectedFile = entry.file
                updateSelectionUi()
                updateAdapterSelection()
            }
        }
    )

    fun show() {
        dialog.setContentView(binding.root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true

        binding.rvZipFiles.layoutManager = LinearLayoutManager(context)
        binding.rvZipFiles.adapter = adapter

        binding.tabLayoutPicker.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                activeTabIndex = tab?.position ?: 0
                if (activeTabIndex == 0) {
                    binding.barFolderPath.isVisible = false
                    loadRecentZips()
                } else {
                    binding.barFolderPath.isVisible = true
                    loadFolder(currentDir)
                }
            }

            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })

        binding.btnFolderUp.setOnClickListener {
            val parent = currentDir.parentFile ?: return@setOnClickListener
            if (isInsideStorageRoot(parent) || sameCanonical(parent, storageRoot)) {
                currentDir = parent
                loadFolder(currentDir)
            }
        }

        binding.btnSystemPicker.setOnClickListener {
            dialog.dismiss()
            onOpenSystemPicker()
        }

        binding.btnConfirmPick.setOnClickListener {
            val picked = selectedFile ?: return@setOnClickListener
            dialog.dismiss()
            onZipSelected(picked)
        }

        dialog.setOnDismissListener {
            loadJob?.cancel()
            scope.cancel()
        }

        updateSelectionUi()
        loadRecentZips()
        dialog.show()
    }

    private fun loadRecentZips() {
        loadJob?.cancel()
        binding.pbScanning.isVisible = true
        binding.tvEmptyPicker.isVisible = false
        adapter.submitList(emptyList(), selectedFile)

        loadJob = scope.launch {
            val entries = withContext(Dispatchers.IO) {
                val seenPaths = mutableSetOf<String>()
                val foundFiles = mutableListOf<File>()
                val roots = listOf(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    File(storageRoot, "Download"),
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
                ).filter { it.exists() && it.isDirectory }

                for (root in roots) {
                    scanForZips(root, depth = 0, maxDepth = 4, seenPaths, foundFiles)
                }

                val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                foundFiles
                    .sortedByDescending { it.lastModified() }
                    .take(150)
                    .map { file ->
                        val parentLabel = file.parentFile?.name.orEmpty().ifBlank { "Storage" }
                        val sizeLabel = ZipProcessor.formatBytes(file.length())
                        val dateLabel = dateFmt.format(Date(file.lastModified()))
                        PickerEntry(
                            file = file,
                            isDirectory = false,
                            meta = "$parentLabel • $sizeLabel • $dateLabel"
                        )
                    }
            }

            binding.pbScanning.isVisible = false
            adapter.submitList(entries, selectedFile)
            binding.tvEmptyPicker.isVisible = entries.isEmpty()
        }
    }

    private fun loadFolder(dir: File) {
        loadJob?.cancel()
        binding.tvCurrentFolder.text = dir.absolutePath
        val canGoUp = !sameCanonical(dir, storageRoot) && dir.parentFile != null
        binding.btnFolderUp.isEnabled = canGoUp
        binding.btnFolderUp.alpha = if (canGoUp) 1f else 0.35f

        binding.pbScanning.isVisible = true
        binding.tvEmptyPicker.isVisible = false
        adapter.submitList(emptyList(), selectedFile)

        loadJob = scope.launch {
            val entries = withContext(Dispatchers.IO) {
                val children = dir.listFiles().orEmpty()
                val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

                val folders = children
                    .filter { it.isDirectory && !it.name.startsWith(".") }
                    .sortedBy { it.name.lowercase(Locale.ROOT) }
                    .map { folder ->
                        val count = folder.listFiles()?.count {
                            !it.name.startsWith(".") && (it.isDirectory || isZipFile(it))
                        } ?: 0
                        PickerEntry(
                            file = folder,
                            isDirectory = true,
                            meta = "مجلد • $count عنصر"
                        )
                    }

                val zips = children
                    .filter { it.isFile && isZipFile(it) }
                    .sortedByDescending { it.lastModified() }
                    .map { file ->
                        val sizeLabel = ZipProcessor.formatBytes(file.length())
                        val dateLabel = dateFmt.format(Date(file.lastModified()))
                        PickerEntry(
                            file = file,
                            isDirectory = false,
                            meta = "$sizeLabel • $dateLabel"
                        )
                    }

                folders + zips
            }

            binding.pbScanning.isVisible = false
            adapter.submitList(entries, selectedFile)
            binding.tvEmptyPicker.isVisible = entries.isEmpty()
        }
    }

    private fun scanForZips(
        dir: File,
        depth: Int,
        maxDepth: Int,
        seenCanonicalPaths: MutableSet<String>,
        out: MutableList<File>
    ) {
        if (depth > maxDepth) return
        val dirCanonical = try {
            dir.canonicalPath
        } catch (_: Exception) {
            return
        }
        if (!seenCanonicalPaths.add("D:$dirCanonical")) return

        val children = dir.listFiles() ?: return
        for (child in children) {
            val name = child.name
            if (name.startsWith(".")) continue
            if (child.isDirectory) {
                scanForZips(child, depth + 1, maxDepth, seenCanonicalPaths, out)
            } else if (child.isFile && isZipFile(child)) {
                val fileCanonical = try {
                    child.canonicalPath
                } catch (_: Exception) {
                    continue
                }
                if (seenCanonicalPaths.add("F:$fileCanonical")) {
                    out.add(child)
                }
            }
        }
    }

    private fun updateSelectionUi() {
        val picked = selectedFile
        binding.btnConfirmPick.isEnabled = picked != null
        binding.btnConfirmPick.alpha = if (picked != null) 1f else 0.5f
        binding.tvPickerSelected.isVisible = picked != null
        if (picked != null) {
            binding.tvPickerSelected.text = "${picked.name} (${ZipProcessor.formatBytes(picked.length())})"
        }
    }

    private fun updateAdapterSelection() {
        adapter.updateSelected(selectedFile)
    }

    private fun isZipFile(file: File): Boolean =
        file.name.lowercase(Locale.ROOT).endsWith(".zip")

    private fun sameCanonical(a: File, b: File): Boolean {
        return try {
            a.canonicalPath == b.canonicalPath
        } catch (_: Exception) {
            a.absolutePath == b.absolutePath
        }
    }

    private fun isInsideStorageRoot(candidate: File): Boolean {
        return try {
            val rootPath = storageRoot.canonicalPath
            val candPath = candidate.canonicalPath
            candPath == rootPath || candPath.startsWith(rootPath + File.separator)
        } catch (_: Exception) {
            false
        }
    }

    private data class PickerEntry(
        val file: File,
        val isDirectory: Boolean,
        val meta: String
    )

    private class ZipEntryAdapter(
        private val onEntryClicked: (PickerEntry) -> Unit
    ) : RecyclerView.Adapter<ZipEntryAdapter.EntryViewHolder>() {

        private var items: List<PickerEntry> = emptyList()
        private var selectedPath: String? = null

        fun submitList(newItems: List<PickerEntry>, selected: File?) {
            items = newItems
            selectedPath = selected?.absolutePath
            notifyDataSetChanged()
        }

        fun updateSelected(selected: File?) {
            selectedPath = selected?.absolutePath
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EntryViewHolder {
            val binding = ItemZipEntryBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return EntryViewHolder(binding)
        }

        override fun onBindViewHolder(holder: EntryViewHolder, position: Int) {
            val entry = items[position]
            val isSelected = !entry.isDirectory && entry.file.absolutePath == selectedPath
            holder.bind(entry, isSelected, onEntryClicked)
        }

        override fun getItemCount(): Int = items.size

        class EntryViewHolder(
            private val binding: ItemZipEntryBinding
        ) : RecyclerView.ViewHolder(binding.root) {

            fun bind(
                entry: PickerEntry,
                isSelected: Boolean,
                onClick: (PickerEntry) -> Unit
            ) {
                binding.tvEntryName.text = entry.file.name
                binding.tvEntryMeta.text = entry.meta

                if (entry.isDirectory) {
                    binding.ivEntryIcon.setImageResource(R.drawable.ic_folder)
                    binding.ivEntryIcon.clearColorFilter()
                } else {
                    binding.ivEntryIcon.setImageResource(R.drawable.ic_folder_zip)
                    val iconTint = if (isSelected) {
                        R.color.accent_emerald
                    } else {
                        R.color.accent_sky
                    }
                    binding.ivEntryIcon.setColorFilter(
                        ContextCompat.getColor(binding.root.context, iconTint)
                    )
                }

                binding.rootZipRow.setBackgroundResource(
                    if (isSelected) R.drawable.bg_zip_item_selected else R.drawable.bg_zip_item_normal
                )
                binding.ivSelectedCheck.isVisible = isSelected
                binding.rootZipRow.setOnClickListener { onClick(entry) }
            }
        }
    }
}
