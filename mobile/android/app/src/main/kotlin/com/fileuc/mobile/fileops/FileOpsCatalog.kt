package com.fileuc.mobile.fileops

import android.content.Context

enum class FileOpsCategory(val title: String, val subtitle: String) {
    IMAGES("Images", "Convert, resize, SVG vectorize & compress photos"),
    PDF("PDF", "Merge, split, convert, lock, unlock & compress"),
    VIDEOS("Videos", "Compress MP4, convert to GIF or extract audio"),
    AUDIO("Audio", "Transcode audio to M4A/AAC or lossless WAV"),
    OFFICE_DATA("Office & Data", "Word, PowerPoint, Excel, CSV & JSON"),
    TEXT_MARKDOWN("Text & Markdown", "Markdown, plain text & HTML documents"),
    ARCHIVES_FILES("Archives & Files", "Create ZIPs, extract archives & batch rename")
}

enum class OpParamRequirement {
    NONE,
    LOCK_PASSWORD,
    UNLOCK_PASSWORD,
    REDUCE_TARGET_BYTES,
    RESIZE_DIMENSIONS,
    RENAME_BASE
}

data class FileOpDef(
    val id: String,
    val label: String,
    val shortChipLabel: String,
    val description: String,
    val category: FileOpsCategory,
    val pickerMimeTypes: Array<String>,
    val allowMultiple: Boolean = true,
    val paramRequirement: OpParamRequirement = OpParamRequirement.NONE,
    val searchKeywords: String = ""
)

object FileOpsCatalog {
    private val MIME_ANY = arrayOf("*/*")
    private val MIME_IMAGE = arrayOf("image/*")
    private val MIME_PDF = arrayOf("application/pdf")
    private val MIME_VIDEO = arrayOf("video/*")
    private val MIME_AUDIO = arrayOf("audio/*")

    val allOps: List<FileOpDef> = listOf(
        // Images
        FileOpDef(
            id = "to_png",
            label = "Convert to PNG",
            shortChipLabel = "To PNG",
            description = "Lossless PNG from JPG, WebP, HEIC, AVIF, BMP or TIFF",
            category = FileOpsCategory.IMAGES,
            pickerMimeTypes = MIME_IMAGE,
            searchKeywords = "png image jpg webp heic avif"
        ),
        FileOpDef(
            id = "to_jpg",
            label = "Convert to JPG",
            shortChipLabel = "To JPG",
            description = "Compact JPEG images for sharing and web",
            category = FileOpsCategory.IMAGES,
            pickerMimeTypes = MIME_IMAGE,
            searchKeywords = "jpg jpeg image png webp heic"
        ),
        FileOpDef(
            id = "to_webp",
            label = "Convert to WebP",
            shortChipLabel = "To WebP",
            description = "Modern lightweight WebP image compression",
            category = FileOpsCategory.IMAGES,
            pickerMimeTypes = MIME_IMAGE,
            searchKeywords = "webp image png jpg"
        ),
        FileOpDef(
            id = "to_pdf",
            label = "Images to PDF",
            shortChipLabel = "Images → PDF",
            description = "Combine one or more images into a single PDF",
            category = FileOpsCategory.IMAGES,
            pickerMimeTypes = MIME_IMAGE,
            searchKeywords = "image pdf combine photos"
        ),
        FileOpDef(
            id = "resize",
            label = "Resize Image",
            shortChipLabel = "Resize",
            description = "Scale images to custom width and height",
            category = FileOpsCategory.IMAGES,
            pickerMimeTypes = MIME_IMAGE,
            paramRequirement = OpParamRequirement.RESIZE_DIMENSIONS,
            searchKeywords = "resize scale dimensions width height"
        ),
        FileOpDef(
            id = "reduce_size",
            label = "Reduce File Size",
            shortChipLabel = "Reduce Size",
            description = "Target a specific KB/MB file size for images or PDFs",
            category = FileOpsCategory.IMAGES,
            pickerMimeTypes = MIME_ANY,
            paramRequirement = OpParamRequirement.REDUCE_TARGET_BYTES,
            searchKeywords = "compress reduce size kb mb shrink"
        ),
        FileOpDef(
            id = "to_grayscale",
            label = "Grayscale Image",
            shortChipLabel = "Grayscale",
            description = "Convert photos into clean monochrome grayscale",
            category = FileOpsCategory.IMAGES,
            pickerMimeTypes = MIME_IMAGE,
            searchKeywords = "black white monochrome grayscale"
        ),
        FileOpDef(
            id = "strip_metadata",
            label = "Strip EXIF Metadata",
            shortChipLabel = "Strip EXIF",
            description = "Remove camera, GPS location & hidden EXIF tags",
            category = FileOpsCategory.IMAGES,
            pickerMimeTypes = MIME_IMAGE,
            searchKeywords = "exif privacy gps metadata strip"
        ),
        FileOpDef(
            id = "to_svg",
            label = "Image to SVG",
            shortChipLabel = "To SVG",
            description = "Embed or vectorize raster image into scalable SVG",
            category = FileOpsCategory.IMAGES,
            pickerMimeTypes = MIME_IMAGE,
            searchKeywords = "svg vector trace image"
        ),
        FileOpDef(
            id = "to_bmp",
            label = "Convert to BMP",
            shortChipLabel = "To BMP",
            description = "Uncompressed Windows bitmap image format",
            category = FileOpsCategory.IMAGES,
            pickerMimeTypes = MIME_IMAGE,
            searchKeywords = "bmp bitmap image"
        ),
        FileOpDef(
            id = "to_tiff",
            label = "Convert to TIFF",
            shortChipLabel = "To TIFF",
            description = "Archival TIFF image output",
            category = FileOpsCategory.IMAGES,
            pickerMimeTypes = MIME_IMAGE,
            searchKeywords = "tiff tif archival image"
        ),
        FileOpDef(
            id = "to_ico",
            label = "Convert to ICO",
            shortChipLabel = "To ICO",
            description = "Create standard 256x256 icon file",
            category = FileOpsCategory.IMAGES,
            pickerMimeTypes = MIME_IMAGE,
            searchKeywords = "ico icon favicon"
        ),
        FileOpDef(
            id = "create_icon_pack",
            label = "Create Icon Pack ZIP",
            shortChipLabel = "Icon Pack",
            description = "Generate multi-size PNG icons (16..512px) in a ZIP",
            category = FileOpsCategory.IMAGES,
            pickerMimeTypes = MIME_ANY,
            allowMultiple = false,
            searchKeywords = "favicon icon pack app icons zip"
        ),

        // PDF
        FileOpDef(
            id = "merge_pdf",
            label = "Merge PDFs",
            shortChipLabel = "Merge PDF",
            description = "Combine multiple PDF documents in order",
            category = FileOpsCategory.PDF,
            pickerMimeTypes = MIME_PDF,
            allowMultiple = true,
            searchKeywords = "pdf merge combine join"
        ),
        FileOpDef(
            id = "split_pdf",
            label = "Split PDF Pages",
            shortChipLabel = "Split PDF",
            description = "Extract every page of a PDF into individual PDF files",
            category = FileOpsCategory.PDF,
            pickerMimeTypes = MIME_PDF,
            allowMultiple = false,
            searchKeywords = "pdf split pages separate"
        ),
        FileOpDef(
            id = "pdf_to_images",
            label = "PDF to Images",
            shortChipLabel = "PDF → Images",
            description = "Render each PDF page as crisp high-resolution PNG",
            category = FileOpsCategory.PDF,
            pickerMimeTypes = MIME_PDF,
            searchKeywords = "pdf png images pages render"
        ),
        FileOpDef(
            id = "compress_pdf",
            label = "Compress PDF",
            shortChipLabel = "Compress PDF",
            description = "Optimize PDF streams cleanly without losing readability",
            category = FileOpsCategory.PDF,
            pickerMimeTypes = MIME_PDF,
            searchKeywords = "pdf compress optimize smaller"
        ),
        FileOpDef(
            id = "pdf_to_docx",
            label = "PDF to DOCX",
            shortChipLabel = "PDF → DOCX",
            description = "Extract PDF text into an editable Word DOCX document",
            category = FileOpsCategory.PDF,
            pickerMimeTypes = MIME_PDF,
            searchKeywords = "pdf word docx editable"
        ),
        FileOpDef(
            id = "pdf_to_excel",
            label = "PDF to Excel",
            shortChipLabel = "PDF → XLSX",
            description = "Export PDF text and rows into an Excel spreadsheet",
            category = FileOpsCategory.PDF,
            pickerMimeTypes = MIME_PDF,
            searchKeywords = "pdf excel xlsx spreadsheet"
        ),
        FileOpDef(
            id = "lock_pdf",
            label = "Lock PDF (Password)",
            shortChipLabel = "Lock PDF",
            description = "Protect PDF with an open password",
            category = FileOpsCategory.PDF,
            pickerMimeTypes = MIME_PDF,
            paramRequirement = OpParamRequirement.LOCK_PASSWORD,
            searchKeywords = "pdf password encrypt lock protect"
        ),
        FileOpDef(
            id = "unlock_pdf",
            label = "Unlock PDF",
            shortChipLabel = "Unlock PDF",
            description = "Remove password protection from an encrypted PDF",
            category = FileOpsCategory.PDF,
            pickerMimeTypes = MIME_PDF,
            paramRequirement = OpParamRequirement.UNLOCK_PASSWORD,
            searchKeywords = "pdf decrypt unlock remove password"
        ),

        // Videos
        FileOpDef(
            id = "compress_video",
            label = "Compress Video",
            shortChipLabel = "Compress Video",
            description = "Re-encode MP4/MOV video with smaller bitrate & resolution",
            category = FileOpsCategory.VIDEOS,
            pickerMimeTypes = MIME_VIDEO,
            searchKeywords = "video mp4 mov compress shrink smaller"
        ),
        FileOpDef(
            id = "video_to_gif",
            label = "Video to GIF",
            shortChipLabel = "Video → GIF",
            description = "Sample video frames into a lightweight looping GIF",
            category = FileOpsCategory.VIDEOS,
            pickerMimeTypes = MIME_VIDEO,
            allowMultiple = false,
            searchKeywords = "video gif animated clip"
        ),
        FileOpDef(
            id = "video_to_m4a",
            label = "Extract Video Audio",
            shortChipLabel = "Video → M4A",
            description = "Extract audio track from video as M4A/AAC",
            category = FileOpsCategory.VIDEOS,
            pickerMimeTypes = MIME_VIDEO,
            searchKeywords = "video audio extract m4a aac mp4"
        ),

        // Audio
        FileOpDef(
            id = "to_aac",
            label = "Convert to M4A / AAC",
            shortChipLabel = "Audio → M4A",
            description = "Hardware-accelerated AAC audio inside M4A container",
            category = FileOpsCategory.AUDIO,
            pickerMimeTypes = MIME_AUDIO,
            searchKeywords = "audio m4a aac mp3 compress"
        ),
        FileOpDef(
            id = "to_wav",
            label = "Convert to WAV",
            shortChipLabel = "To WAV",
            description = "Decode audio or video track to uncompressed PCM WAV",
            category = FileOpsCategory.AUDIO,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "audio wav pcm lossless decode"
        ),

        // Office & Data
        FileOpDef(
            id = "doc_to_pdf",
            label = "DOCX to PDF",
            shortChipLabel = "DOCX → PDF",
            description = "Convert Word documents cleanly into PDF offline",
            category = FileOpsCategory.OFFICE_DATA,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "word doc docx pdf document"
        ),
        FileOpDef(
            id = "pptx_to_pdf",
            label = "PPTX to PDF",
            shortChipLabel = "PPTX → PDF",
            description = "Export PowerPoint slide decks into PDF pages",
            category = FileOpsCategory.OFFICE_DATA,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "powerpoint pptx slides pdf"
        ),
        FileOpDef(
            id = "excel_to_pdf",
            label = "Excel to PDF",
            shortChipLabel = "XLSX → PDF",
            description = "Render Excel workbooks into formatted PDF tables",
            category = FileOpsCategory.OFFICE_DATA,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "excel xlsx xls pdf sheet"
        ),
        FileOpDef(
            id = "xlsx_to_csv",
            label = "Excel to CSV",
            shortChipLabel = "XLSX → CSV",
            description = "Export spreadsheet cells as standard CSV",
            category = FileOpsCategory.OFFICE_DATA,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "excel xlsx csv table"
        ),
        FileOpDef(
            id = "xlsx_to_json",
            label = "Excel to JSON",
            shortChipLabel = "XLSX → JSON",
            description = "Convert spreadsheet rows into structured JSON",
            category = FileOpsCategory.OFFICE_DATA,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "excel xlsx json"
        ),
        FileOpDef(
            id = "csv_to_xlsx",
            label = "CSV to Excel",
            shortChipLabel = "CSV → XLSX",
            description = "Turn CSV data into a native Excel .xlsx workbook",
            category = FileOpsCategory.OFFICE_DATA,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "csv excel xlsx"
        ),
        FileOpDef(
            id = "csv_to_json",
            label = "CSV to JSON",
            shortChipLabel = "CSV → JSON",
            description = "Convert CSV rows into formatted JSON array",
            category = FileOpsCategory.OFFICE_DATA,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "csv json"
        ),
        FileOpDef(
            id = "json_to_xlsx",
            label = "JSON to Excel",
            shortChipLabel = "JSON → XLSX",
            description = "Flatten JSON records into an Excel spreadsheet",
            category = FileOpsCategory.OFFICE_DATA,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "json excel xlsx"
        ),
        FileOpDef(
            id = "json_to_csv",
            label = "JSON to CSV",
            shortChipLabel = "JSON → CSV",
            description = "Convert JSON array objects into CSV rows",
            category = FileOpsCategory.OFFICE_DATA,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "json csv"
        ),

        // Text & Markdown
        FileOpDef(
            id = "md_to_pdf",
            label = "Markdown to PDF",
            shortChipLabel = "MD → PDF",
            description = "Typeset Markdown notes with headings and code into PDF",
            category = FileOpsCategory.TEXT_MARKDOWN,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "markdown md pdf notes"
        ),
        FileOpDef(
            id = "txt_to_pdf",
            label = "Text to PDF",
            shortChipLabel = "TXT → PDF",
            description = "Convert plain text files into readable PDF pages",
            category = FileOpsCategory.TEXT_MARKDOWN,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "text txt pdf"
        ),
        FileOpDef(
            id = "html_to_pdf",
            label = "HTML to PDF",
            shortChipLabel = "HTML → PDF",
            description = "Render local HTML pages directly to PDF",
            category = FileOpsCategory.TEXT_MARKDOWN,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "html web pdf"
        ),
        FileOpDef(
            id = "to_html",
            label = "Text / Markdown to HTML",
            shortChipLabel = "To HTML",
            description = "Convert Markdown or plain text to styled HTML",
            category = FileOpsCategory.TEXT_MARKDOWN,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "markdown text html"
        ),
        FileOpDef(
            id = "md_to_txt",
            label = "Markdown to Text",
            shortChipLabel = "MD → TXT",
            description = "Strip Markdown formatting into clean plain text",
            category = FileOpsCategory.TEXT_MARKDOWN,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "markdown txt plain text"
        ),
        FileOpDef(
            id = "txt_to_md",
            label = "Text to Markdown",
            shortChipLabel = "TXT → MD",
            description = "Wrap plain text into a .md Markdown document",
            category = FileOpsCategory.TEXT_MARKDOWN,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "text txt markdown md"
        ),

        // Archives & Files
        FileOpDef(
            id = "create_zip",
            label = "Create ZIP Archive",
            shortChipLabel = "To ZIP",
            description = "Bundle one or more files into a compressed .zip archive",
            category = FileOpsCategory.ARCHIVES_FILES,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "zip archive bundle compress folder"
        ),
        FileOpDef(
            id = "extract_archive",
            label = "Extract Archive",
            shortChipLabel = "Extract",
            description = "Unpack .zip, .tar, or .tar.gz archives into Downloads/FileUC",
            category = FileOpsCategory.ARCHIVES_FILES,
            pickerMimeTypes = MIME_ANY,
            searchKeywords = "unzip extract zip tar gz"
        ),
        FileOpDef(
            id = "bulk_rename",
            label = "Bulk Rename",
            shortChipLabel = "Bulk Rename",
            description = "Rename selected files cleanly with sequential numbering",
            category = FileOpsCategory.ARCHIVES_FILES,
            pickerMimeTypes = MIME_ANY,
            allowMultiple = true,
            paramRequirement = OpParamRequirement.RENAME_BASE,
            searchKeywords = "rename batch sequential files"
        )
    )

    private val byIdMap: Map<String, FileOpDef> = allOps.associateBy { it.id }

    fun findById(id: String): FileOpDef? = byIdMap[id]

    fun opsForCategory(category: FileOpsCategory): List<FileOpDef> =
        allOps.filter { it.category == category }

    fun sortActionIdsByMru(detectedIds: List<String>, recentIds: List<String>): List<String> {
        if (detectedIds.isEmpty()) return emptyList()
        val recentRank = HashMap<String, Int>(recentIds.size)
        recentIds.forEachIndexed { idx, id ->
            if (!recentRank.containsKey(id)) {
                recentRank[id] = idx
            }
        }
        return detectedIds
            .distinct()
            .withIndex()
            .sortedWith(
                compareBy<IndexedValue<String>>(
                    { recentRank[it.value] ?: Int.MAX_VALUE },
                    { it.index }
                )
            )
            .map { it.value }
    }

    fun formatEtaSeconds(seconds: Long): String {
        val clamped = seconds.coerceAtLeast(1L)
        return when {
            clamped < 60L -> "~${clamped}s left"
            else -> {
                val mins = clamped / 60L
                val secs = clamped % 60L
                if (secs == 0L) "~${mins}m left" else "~${mins}m ${secs}s left"
            }
        }
    }
}

object RecentOpsStore {
    private const val PREFS_NAME = "fileuc_ui_prefs"
    private const val KEY_RECENT_OPS = "recent_file_ops_order"
    private const val MAX_RECENT = 24

    fun getRecentOpIds(context: Context): List<String> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_RECENT_OPS, "")
            .orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun recordUsage(context: Context, actionId: String) {
        val clean = actionId.trim()
        if (clean.isEmpty()) return
        val existing = getRecentOpIds(context).filterNot { it == clean }
        val updated = (listOf(clean) + existing).take(MAX_RECENT)
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RECENT_OPS, updated.joinToString(","))
            .apply()
    }
}
