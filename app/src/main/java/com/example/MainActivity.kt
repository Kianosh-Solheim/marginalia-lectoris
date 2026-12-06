package com.example

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.local.DocumentEntity
import com.example.ui.AddDocumentDialog
import com.example.ui.AppNavSection
import com.example.ui.HomeScreen
import com.example.ui.FolderPartBanner
import com.example.ui.ReaderScreen
import com.example.ui.ReaderViewModel
import com.example.ui.SettingsScreen
import com.example.ui.WidgetPinnedBooksManagerDialog
import com.example.ui.theme.ReadMarkTheme
import com.example.widget.PinnedBooksWidgetProvider
import com.example.widget.ReadingPosition
import com.example.widget.ResumeTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

import androidx.fragment.app.FragmentActivity

class MainActivity : FragmentActivity() {

    private val viewModel: ReaderViewModel by viewModels()
    private val _openWidgetManagerRequest = MutableStateFlow(false)
    val openWidgetManagerRequest = _openWidgetManagerRequest.asStateFlow()

    private val _configuringAppWidgetId = MutableStateFlow<Int?>(null)
    val configuringAppWidgetId = _configuringAppWidgetId.asStateFlow()

    private val _incomingSharedUri = MutableStateFlow<android.net.Uri?>(null)
    val incomingSharedUri = _incomingSharedUri.asStateFlow()

    private val _incomingSharedText = MutableStateFlow<String?>(null)
    val incomingSharedText = _incomingSharedText.asStateFlow()

    override fun onPause() {
        super.onPause()
        // Notes made here go to a paired tablet when the app is left (kept for later when it can't be reached).
        com.example.reader.TabletLink.syncSoon(this, 300)
    }

    override fun onResume() {
        super.onResume()
        com.example.reader.FolderSync.scanSoon()
        // A phone paired with a tablet: exchange listening places (does nothing when not paired).
        com.example.reader.TabletLink.init(this)
        com.example.reader.TabletLink.syncSoon(this, 500)
        // Settings → Updates: a quiet check for a new version, and carrying on after "Install unknown apps".
        com.example.reader.AppUpdater.checkSoon(this)
        com.example.reader.AppUpdater.resumeAfterPermission(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        CrashLog.install(applicationContext)   // keeps the error of any crash, for Settings → Why the app closed
        com.example.reader.SearchIndex.kick(this)   // full-text index of the books, in the background
        super.onCreate(savedInstanceState)
        com.example.reader.BibStore.init(applicationContext)
        com.example.reader.EditedVolumes.init(applicationContext)
        com.example.reader.FolderBooks.init(applicationContext)
        com.example.server.WebServer.loadPrefs(applicationContext)
        // Book folders ↔ app: the Markdown, RIS and BibTeX files in each folder are kept in step.
        com.example.reader.FolderSync.start(applicationContext)
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
        }
        enableEdgeToEdge()
        setContent {
            ReadMarkTheme {
                com.example.ui.KeepScreenOnEffect(this)
                // A restore started from the web view waits for confirmation here.
                com.example.ui.WebRestoreRequestDialog()
                Surface(modifier = Modifier.fillMaxSize()) {
                    val openWidgetMgr by openWidgetManagerRequest.collectAsStateWithLifecycle()
                    val configWidgetId by configuringAppWidgetId.collectAsStateWithLifecycle()
                    val sharedUri by incomingSharedUri.collectAsStateWithLifecycle()
                    val sharedText by incomingSharedText.collectAsStateWithLifecycle()
                    ReadMarkApp(
                        viewModel = viewModel,
                        externalShowWidgetManager = openWidgetMgr,
                        configuringAppWidgetId = configWidgetId,
                        incomingSharedUri = sharedUri,
                        incomingSharedText = sharedText,
                        onClearSharedRequest = {
                            _incomingSharedUri.value = null
                            _incomingSharedText.value = null
                        },
                        onClearWidgetManagerRequest = {
                            _openWidgetManagerRequest.value = false
                            _configuringAppWidgetId.value = null
                        },
                        onFinishWidgetConfig = { appWidgetId ->
                            val resultValue = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                            setResult(Activity.RESULT_OK, resultValue)
                            _openWidgetManagerRequest.value = false
                            _configuringAppWidgetId.value = null
                            finish()
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    @Suppress("DEPRECATION")
    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val docId = intent.getLongExtra(PinnedBooksWidgetProvider.EXTRA_OPEN_DOCUMENT_ID, -1L)
        if (docId > 0L) {
            val hasResumeExtras = intent.hasExtra("extra_resume_cfi") ||
                intent.hasExtra("extra_resume_paragraph") ||
                intent.hasExtra("extra_resume_offset") ||
                intent.hasExtra("extra_resume_loc") ||
                intent.hasExtra("extra_resume_page")
            val resume = if (hasResumeExtras) {
                val cfi = intent.getStringExtra("extra_resume_cfi").orEmpty()
                val paragraph = intent.getIntExtra("extra_resume_paragraph", 0)
                val offset = intent.getIntExtra("extra_resume_offset", 0)
                val loc = intent.getIntExtra("extra_resume_loc", 0)
                val page = intent.getIntExtra("extra_resume_page", 1)
                ResumeTarget(ReadingPosition(cfi = cfi, paragraph = paragraph, offset = offset, loc = loc), page)
            } else {
                null
            }
            viewModel.openDocumentById(docId, resume)
            intent.removeExtra(PinnedBooksWidgetProvider.EXTRA_OPEN_DOCUMENT_ID)
            intent.removeExtra("extra_resume_cfi")
            intent.removeExtra("extra_resume_paragraph")
            intent.removeExtra("extra_resume_offset")
            intent.removeExtra("extra_resume_loc")
            intent.removeExtra("extra_resume_page")
            return
        }

        val isWidgetConfigAction = intent.action == AppWidgetManager.ACTION_APPWIDGET_CONFIGURE ||
            intent.action == PinnedBooksWidgetProvider.ACTION_CONFIGURE_WIDGET_PINS ||
            intent.getBooleanExtra(PinnedBooksWidgetProvider.EXTRA_OPEN_WIDGET_MANAGER, false)
        if (isWidgetConfigAction) {
            val widgetId = intent.getIntExtra(
                AppWidgetManager.EXTRA_APPWIDGET_ID,
                AppWidgetManager.INVALID_APPWIDGET_ID
            )
            if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                _configuringAppWidgetId.value = widgetId
            }
            _openWidgetManagerRequest.value = true
            intent.removeExtra(PinnedBooksWidgetProvider.EXTRA_OPEN_WIDGET_MANAGER)
            return
        }

        when (intent.action) {
            Intent.ACTION_SEND -> {
                val streamUri = intent.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)
                    ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
                val extraText = intent.getStringExtra(Intent.EXTRA_TEXT)
                if (streamUri != null) {
                    _incomingSharedUri.value = streamUri
                    intent.removeExtra(Intent.EXTRA_STREAM)
                } else if (!extraText.isNullOrBlank()) {
                    _incomingSharedText.value = extraText
                    intent.removeExtra(Intent.EXTRA_TEXT)
                }
                intent.action = Intent.ACTION_MAIN
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = intent.getParcelableArrayListExtra<android.net.Uri>(Intent.EXTRA_STREAM)
                val firstUri = uris?.firstOrNull()
                    ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
                if (firstUri != null) {
                    _incomingSharedUri.value = firstUri
                    intent.removeExtra(Intent.EXTRA_STREAM)
                }
                intent.action = Intent.ACTION_MAIN
            }
            Intent.ACTION_VIEW -> {
                val dataUri = intent.data
                    ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
                if (dataUri != null) {
                    _incomingSharedUri.value = dataUri
                    intent.data = null
                }
                intent.action = Intent.ACTION_MAIN
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (viewModel.activeDocument.value != null &&
            viewModel.settings.value.volumeKeyNavigation &&
            !viewModel.isTtsCurrentlyPlaying.value
        ) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        viewModel.navigatePagePrevious()
                    }
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        viewModel.navigatePageNext()
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // Physical volume up/down buttons page turn navigation (bypassed when TTS is playing so volume keys adjust actual audio volume)
        if (viewModel.activeDocument.value != null &&
            viewModel.settings.value.volumeKeyNavigation &&
            !viewModel.isTtsCurrentlyPlaying.value
        ) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    viewModel.navigatePagePrevious()
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    viewModel.navigatePageNext()
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (viewModel.activeDocument.value != null &&
            viewModel.settings.value.volumeKeyNavigation &&
            !viewModel.isTtsCurrentlyPlaying.value
        ) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> return true
            }
        }
        return super.onKeyUp(keyCode, event)
    }
}

@Composable
fun ReadMarkApp(
    viewModel: ReaderViewModel,
    externalShowWidgetManager: Boolean = false,
    configuringAppWidgetId: Int? = null,
    incomingSharedUri: android.net.Uri? = null,
    incomingSharedText: String? = null,
    onClearSharedRequest: () -> Unit = {},
    onClearWidgetManagerRequest: () -> Unit = {},
    onFinishWidgetConfig: (Int) -> Unit = {}
) {
    val context = LocalContext.current

    val currentSection by viewModel.currentSection.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val documents by viewModel.allDocuments.collectAsStateWithLifecycle()
    val recentDocuments by viewModel.recentDocuments.collectAsStateWithLifecycle()
    val allHighlights by viewModel.allHighlights.collectAsStateWithLifecycle()
    val activeDocument by viewModel.activeDocument.collectAsStateWithLifecycle()
    val pendingHighlightRequest by viewModel.pendingHighlightRequest.collectAsStateWithLifecycle()
    val activeHighlights by viewModel.activeDocumentHighlights.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val everyDocument by viewModel.everyDocument.collectAsStateWithLifecycle()
    val folderVersion by com.example.reader.FolderBooks.version.collectAsStateWithLifecycle()

    var showAddDialog by remember { mutableStateOf(false) }
    var showWidgetManagerDialog by remember { mutableStateOf(false) }
    var isSettingsOpen by remember { mutableStateOf(false) }
    // The notes view (its first page as a hash), or null when it is closed. It opens over the reader too.
    var notesViewHash by remember { mutableStateOf<String?>(null) }
    val notesAsked by com.example.ui.NotesViewNav.request.collectAsStateWithLifecycle()
    // The notes view is made ahead, a little after start, so it opens at once.
    androidx.compose.runtime.LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(5000); com.example.ui.NotesWeb.prewarm(context)
        // The handwriting models too (tablets), so the first line written is read at once.
        if (context.resources.configuration.smallestScreenWidthDp >= 600)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.example.reader.InkRecognizer.prefetch() }
    }
    // The native note page (writing with the pen), over the notes view or the reader.
    var noteWriteId by remember { mutableStateOf<Long?>(null) }
    val noteAsked by com.example.ui.NoteWriteNav.request.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(noteAsked) {
        val id = noteAsked
        if (id != null) { noteWriteId = id; com.example.ui.NoteWriteNav.request.value = null }
    }
    // The paper page of a person, concept or freehand note (kind, name), over the notes view.
    var knowPaper by remember { mutableStateOf<Pair<String, String>?>(null) }
    val paperAsked by com.example.ui.KnowPaperNav.request.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(paperAsked) {
        val p = paperAsked
        if (p != null) { knowPaper = p; if (notesViewHash != null) notesViewHash = ""; com.example.ui.KnowPaperNav.request.value = null }
    }
    androidx.compose.runtime.LaunchedEffect(notesAsked) {
        val h = notesAsked
        if (h != null && notesViewHash == null) { notesViewHash = h; com.example.ui.NotesViewNav.request.value = null }
    }
    // Edited volume whose chapter list is open (stays open behind the reader, so Back returns to it).
    var volumeDocId by remember { mutableStateOf<Long?>(null) }
    // Folder book whose chapter list is open (also stays open behind the reader).
    var folderDocId by remember { mutableStateOf<Long?>(null) }
    var addToFolderDoc by remember { mutableStateOf<com.example.data.local.DocumentEntity?>(null) }
    var creatingFolderBook by remember { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val openFromLibrary: (com.example.data.local.DocumentEntity) -> Unit = { doc ->
        when {
            com.example.reader.ZoteroPlaceholders.isPlaceholder(doc) -> com.example.ui.placeholderOpen.value = doc.id
            com.example.reader.FolderBooks.isFolder(doc) -> folderDocId = doc.id
            com.example.reader.EditedVolumes.isEditedVolume(context, doc) -> volumeDocId = doc.id
            else -> viewModel.openDocument(doc)
        }
    }

    when {
        knowPaper != null -> {
            val (kind, name) = knowPaper!!
            com.example.ui.KnowPaperScreen(kind = kind, name = name, onClose = { knowPaper = null })
        }

        noteWriteId != null && allHighlights.any { it.id == noteWriteId } -> {
            val hl = allHighlights.first { it.id == noteWriteId }
            val doc = everyDocument.firstOrNull { it.id == hl.documentId }
            val titles = remember(allHighlights) { allHighlights.map { it.title }.filter { it.isNotBlank() }.distinct() }
            com.example.ui.NoteWriteScreen(
                note = hl,
                document = doc,
                otherTitles = titles,
                onSave = { viewModel.updateHighlight(it) },
                onClose = { noteWriteId = null },
                onOpenBook = {
                    noteWriteId = null; notesViewHash = null
                    if (doc != null) viewModel.openDocument(doc, overridePage = hl.pageNumber, targetHighlight = hl)
                },
                onOpenWeb = { noteWriteId = null; notesViewHash = "#/notes/n/${hl.id}?web=1" }
            )
        }

        notesViewHash != null -> {
            com.example.ui.NotesViewScreen(
                startHash = notesViewHash!!,
                onClose = { notesViewHash = null },
                onOpenNote = { id -> notesViewHash = ""; noteWriteId = id },
                onOpenDocument = { docId, highlightId, page ->
                    val doc = everyDocument.firstOrNull { it.id == docId }
                    if (doc != null) {
                        notesViewHash = null
                        val hl = allHighlights.firstOrNull { it.id == highlightId && highlightId > 0 }
                        viewModel.openDocument(doc, overridePage = page.takeIf { it >= 1 } ?: hl?.pageNumber, targetHighlight = hl)
                    }
                }
            )
        }

        activeDocument != null -> {
            val doc = activeDocument!!
            var readerPlace by remember(doc.id) { mutableStateOf(doc.currentPage to doc.totalPages) }
            // The book's other edition (a PDF and its EPUB), and the notes of both, through the book's page map.
            val pageMap by androidx.compose.runtime.produceState<com.example.reader.SharedNotes.PageMap?>(null, doc.id, doc.filePath) { value = com.example.reader.SharedNotes.load(context, doc) }
            val noteView = remember(activeHighlights, doc.filePath, pageMap) { com.example.reader.SharedNotes.view(context, doc, activeHighlights, pageMap) }
            val otherEdition = remember(doc.filePath, pageMap) { com.example.reader.SharedNotes.otherEdition(doc, pageMap) }
            val partNav = remember(doc.id, folderVersion) { com.example.reader.FolderBooks.neighbours(doc.id) }
            androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
            androidx.compose.runtime.key(doc.id, doc.filePath) {
            ReaderScreen(
                document = doc,
                initialPage = doc.currentPage,
                initialHighlightRequest = pendingHighlightRequest,
                onClearInitialHighlightRequest = { viewModel.clearPendingHighlightRequest() },
                // Notes made in another file of the item are not drawn in this one, unless it is the other edition of the book.
                highlights = noteView.notes,
                sharedNoteHref = { id -> noteView.hrefs[id] },
                editionSwitchLabel = otherEdition?.second,
                onSwitchEdition = { label, pdfPage -> viewModel.switchEdition(doc, label, pdfPage) },
                initialPrintPage = viewModel.pendingPrintPage.collectAsStateWithLifecycle().value,
                onClearInitialPrintPage = { viewModel.clearPendingPrintPage() },
                settings = settings,
                pageTurnTrigger = viewModel.pageTurnTrigger,
                onNavigateBack = { com.example.reader.ActiveCourse.current.value = null; viewModel.closeDocument() },
                onProgressUpdate = { page, total ->
                    readerPlace = page to total
                    viewModel.updateReadingProgress(doc.id, page, total)
                    com.example.reader.ActiveCourse.onPage(context, doc.id, page)
                },
                onAddHighlight = { title, quote, notes, page, printedPage, chapter, colorHex, tags, paragraphCitation, pageEquivalent, epubCfi ->
                    viewModel.addHighlight(
                        documentId = doc.id,
                        title = title,
                        highlightedText = quote,
                        userNotes = notes,
                        pageNumber = page,
                        printedPageLabel = printedPage,
                        chapterTitle = chapter,
                        colorHex = colorHex,
                        tags = tags,
                        paragraphCitation = paragraphCitation,
                        pageEquivalent = pageEquivalent,
                        epubCfi = epubCfi
                    )
                },
                onUpdateHighlight = { updatedHighlight ->
                    // a note of the other edition keeps its own place; only what was changed in it is saved
                    viewModel.updateHighlight(if (updatedHighlight.id in noteView.shared) com.example.reader.SharedNotes.restorePlace(updatedHighlight, activeHighlights.firstOrNull { it.id == updatedHighlight.id }) else updatedHighlight)
                },
                onDeleteHighlight = { highlight ->
                    viewModel.deleteHighlight(highlight)
                },
                onExportVaultZip = {
                    viewModel.exportVaultZip(context, doc, activeHighlights)
                },
                onExportMoc = {
                    viewModel.exportMoc(context, doc, activeHighlights)
                },
                onExportSingleHighlight = { highlight ->
                    viewModel.exportSingleHighlight(context, highlight, doc)
                },
                onExportObsidianMarkdown = {
                    viewModel.exportUnifiedObsidianMarkdown(context, doc, activeHighlights)
                },
                onCopyObsidianMarkdown = {
                    viewModel.copyUnifiedObsidianMarkdown(context, doc, activeHighlights)
                },
                onSyncToObsidianVault = {
                    viewModel.syncToObsidianVault(context, doc, activeHighlights)
                },
                onSaveChapters = { chaptersJson ->
                    viewModel.updateDocumentChapters(doc.id, chaptersJson)
                },
                onUpdatePdfCrop = { left, top, right, bottom ->
                    viewModel.updateDocumentPdfCrop(doc.id, left, top, right, bottom)
                },
                onUpdatePdfTextExtractionConfig = { mode, overridesJson, ocrLanguage ->
                    viewModel.updateDocumentTextExtractionConfig(doc.id, mode, overridesJson, ocrLanguage)
                },
                onToggleWidgetPin = {
                    val willPin = !doc.isPinnedToWidget
                    viewModel.toggleDocumentWidgetPin(doc)
                    Toast.makeText(
                        context,
                        if (willPin) "Pinned \"${doc.title}\" to Home Screen Widget!"
                        else "Unpinned \"${doc.title}\" from Home Screen Widget",
                        Toast.LENGTH_SHORT
                    ).show()
                },
                onUpdateDocumentAuthor = { newAuthor ->
                    viewModel.updateDocumentAuthor(doc.id, newAuthor)
                },
                onUpdateDocumentSummary = { newSummary ->
                    viewModel.updateDocumentSummary(doc.id, newSummary)
                },
                onSaveSettings = { updated ->
                    viewModel.saveSettings(updated)
                },
                onTtsPlayingChanged = { isPlaying ->
                    viewModel.setTtsPlayingState(isPlaying)
                }
            )
            }
            if (partNav != null) {
                FolderPartBanner(
                    partId = doc.id,
                    atEnd = readerPlace.second > 0 && readerPlace.first >= readerPlace.second,
                    everyDocument = everyDocument,
                    onOpen = { next -> viewModel.openDocument(next) }
                )
            }
            }
        }

        isSettingsOpen -> {
            BackHandler { isSettingsOpen = false }
            SettingsScreen(
                currentSettings = settings,
                onSaveSettings = { updated ->
                    viewModel.saveSettings(updated)
                },
                onNavigateBack = { isSettingsOpen = false },
                onOpenWidgetManager = {
                    isSettingsOpen = false
                    showWidgetManagerDialog = true
                }
            )
        }

        folderDocId != null && everyDocument.any { it.id == folderDocId } -> {
            val fdoc = everyDocument.first { it.id == folderDocId }
            BackHandler { folderDocId = null }
            com.example.ui.FolderBookScreen(
                folder = fdoc,
                everyDocument = everyDocument,
                highlights = allHighlights,
                onBack = { folderDocId = null },
                onOpenPart = { part -> viewModel.openDocument(part) },
                onContinue = { viewModel.openDocument(fdoc) },
                onDelete = {
                    folderDocId = null
                    viewModel.deleteDocument(fdoc)
                }
            )
        }

        volumeDocId != null && (documents.any { it.id == volumeDocId } || recentDocuments.any { it.id == volumeDocId }) -> {
            val vdoc = (documents.firstOrNull { it.id == volumeDocId } ?: recentDocuments.first { it.id == volumeDocId })
            BackHandler { volumeDocId = null }
            com.example.ui.EditedVolumeScreen(
                document = vdoc,
                highlights = allHighlights.filter { it.documentId == vdoc.id },
                settings = settings,
                onBack = { volumeDocId = null },
                onOpenAtPage = { page -> viewModel.openDocument(vdoc, overridePage = page) },
                onContinue = { viewModel.openDocument(vdoc) },
                onNotEditedVolume = { volumeDocId = null }
            )
        }

        else -> {
            HomeScreen(
                currentSection = currentSection,
                searchQuery = searchQuery,
                documents = documents,
                recentDocuments = recentDocuments,
                allHighlights = allHighlights,
                settings = settings,
                onSelectSection = { section ->
                    viewModel.selectSection(section)
                },
                onUpdateSearchQuery = { query ->
                    viewModel.updateSearchQuery(query)
                },
                onOpenDocument = openFromLibrary,
                onOpenChapters = { doc ->
                    com.example.reader.EditedVolumes.setEnabled(context, doc, true)
                    volumeDocId = doc.id
                },
                onOpenDocumentWithResume = { doc, resume ->
                    viewModel.openDocumentById(doc.id, resume)
                },
                onOpenDocumentAtPage = { doc, page, highlight ->
                    viewModel.openDocument(doc, overridePage = page, targetHighlight = highlight)
                },
                onOpenSettings = { isSettingsOpen = true },
                onAddToFolderBook = { doc -> addToFolderDoc = doc },
                onChangeCategory = { doc, cat -> viewModel.changeCategory(doc, cat) },
                onNewFolderBook = { creatingFolderBook = true },
                onOpenAllHighlights = { notesViewHash = "#/notes" },
                onAddDocumentClick = { showAddDialog = true },
                onToggleBookWidgetPin = { doc ->
                    val willPin = !doc.isPinnedToWidget
                    viewModel.toggleDocumentWidgetPin(doc)
                    Toast.makeText(
                        context,
                        if (willPin) "Pinned \"${doc.title}\" to Home Screen Widget!"
                        else "Unpinned \"${doc.title}\" from Home Screen Widget",
                        Toast.LENGTH_SHORT
                    ).show()
                },
                onOpenWidgetManager = { showWidgetManagerDialog = true },
                onDeleteDocument = { doc ->
                    viewModel.deleteDocument(doc)
                    Toast.makeText(
                        context,
                        "Deleted \"${doc.title}\"",
                        Toast.LENGTH_SHORT
                    ).show()
                },
                onUpdateDocumentInfo = { doc, newTitle, newAuthor, newTags, newCoverBitmap, resetToDefaultCover ->
                    viewModel.updateDocumentInfo(
                        document = doc,
                        newTitle = newTitle,
                        newAuthor = newAuthor,
                        newTags = newTags,
                        newCoverBitmap = newCoverBitmap,
                        resetToDefaultCover = resetToDefaultCover,
                        newSummary = doc.summary
                    )
                    Toast.makeText(
                        context,
                        "Updated info for \"$newTitle\"",
                        Toast.LENGTH_SHORT
                    ).show()
                },
                onUpdateDocumentSummary = { docId, newSummary ->
                    viewModel.updateDocumentSummary(docId, newSummary)
                },
                onExportSingleHighlight = { highlight, doc ->
                    viewModel.exportSingleHighlight(context, highlight, doc)
                },
                onExportMoc = { doc, docHighlights ->
                    viewModel.exportMoc(context, doc, docHighlights)
                },
                onExportCompleteBundleZip = { doc, docHighlights, onResult ->
                    viewModel.exportCompleteBundleAsZip(context, doc, docHighlights, onResult)
                },
                onExportCompleteBundleFolder = { doc, docHighlights, targetParentFolder, onResult ->
                    viewModel.exportCompleteBundleAsFolder(context, doc, docHighlights, targetParentFolder, onResult)
                },
                onShareSourceFile = { doc ->
                    viewModel.shareSourceDocumentFile(context, doc)
                },
                onShareSelectedHighlights = { selectedHighlights, doc ->
                    viewModel.shareSelectedHighlightsAsMd(context, selectedHighlights, doc)
                },
                onShareAllNotesAndMocOnly = { doc, docHighlights, asZip ->
                    viewModel.shareAllNotesAndMocOnly(context, doc, docHighlights, asZip)
                },
                onUpdateCoverAspectRatio = { docId, ratio ->
                    viewModel.updateDocumentCoverAspectRatio(docId, ratio)
                },
                onUpdateEstimatedReadingMinutes = { docId, minutes ->
                    viewModel.updateDocumentEstimatedReadingMinutes(docId, minutes)
                }
            )
        }
    }

    if (showWidgetManagerDialog || externalShowWidgetManager) {
        WidgetPinnedBooksManagerDialog(
            documents = recentDocuments,
            maxPinnedBooks = settings.maxPinnedBooksInWidget,
            configuringAppWidgetId = configuringAppWidgetId,
            onToggleBookPin = { doc ->
                viewModel.toggleDocumentWidgetPin(doc)
            },
            onUpdateMaxPinnedBooks = { newMax ->
                viewModel.updateMaxPinnedBooksInWidget(newMax, configuringAppWidgetId)
            },
            onOpenBookFromWidget = { doc ->
                showWidgetManagerDialog = false
                onClearWidgetManagerRequest()
                viewModel.openDocument(doc)
            },
            onOpenDocumentWithResume = { doc, resume ->
                showWidgetManagerDialog = false
                onClearWidgetManagerRequest()
                viewModel.openDocumentById(doc.id, resume)
            },
            onDismiss = {
                showWidgetManagerDialog = false
                onClearWidgetManagerRequest()
            },
            onFinishWidgetConfiguration = { appWidgetId ->
                showWidgetManagerDialog = false
                onFinishWidgetConfig(appWidgetId)
            }
        )
    }

    addToFolderDoc?.let { target ->
        com.example.ui.AddToFolderBookDialog(
            document = target,
            everyDocument = everyDocument,
            onDismiss = { addToFolderDoc = null },
            onDone = { folder ->
                addToFolderDoc = null
                Toast.makeText(context, "Added to “${folder.title}”", Toast.LENGTH_SHORT).show()
            }
        )
    }
    if (creatingFolderBook) {
        com.example.ui.FolderBookDetailsDialog(
            onDismiss = { creatingFolderBook = false },
            onSave = { t, e, tags, summary ->
                creatingFolderBook = false
                scope.launch {
                    val f = com.example.reader.FolderBooks.create(context, t, e)
                    if (tags.isNotBlank() || summary.isNotBlank()) com.example.reader.FolderBooks.updateInfo(context, f.id, t, e, tags, summary)
                    folderDocId = f.id
                }
            }
        )
    }

    val hasSharedDocumentRequest = incomingSharedUri != null || !incomingSharedText.isNullOrBlank()
    if (showAddDialog || hasSharedDocumentRequest) {
        AddDocumentDialog(
            customStoragePath = settings.customStoragePath,
            storageLocationType = settings.storageLocationType,
            initialSharedUri = incomingSharedUri,
            initialSharedText = incomingSharedText,
            onDismiss = {
                showAddDialog = false
                onClearSharedRequest()
            },
            onSavedDirectly = { doc, message, openImmediately ->
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                // On a phone paired with a tablet, a dispatch goes to the tablet (which keeps its seven days and notes).
                com.example.reader.TabletLink.syncSoon(context)
                showAddDialog = false
                onClearSharedRequest()
                if (openImmediately) viewModel.openDocument(doc)
            },
            onAddDocument = { title, author, category, fileType, filePath, coverName, totalPages, coverUri, openImmediately ->
                viewModel.addDocument(
                    title = title,
                    author = author,
                    category = category,
                    fileType = fileType,
                    filePath = filePath,
                    coverDrawableName = coverName,
                    totalPages = totalPages,
                    coverUri = coverUri,
                    openImmediately = openImmediately
                )
                if (hasSharedDocumentRequest) {
                    Toast.makeText(
                        context,
                        "Saved \"$title\" to Marginalia Lectoris!",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                showAddDialog = false
                onClearSharedRequest()
            }
        )
    }
}
