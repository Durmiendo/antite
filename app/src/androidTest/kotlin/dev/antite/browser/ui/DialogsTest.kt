package dev.antite.browser.ui

import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.antite.browser.DialogButton
import dev.antite.browser.UiDialog
import dev.antite.browser.data.MediaVault
import dev.antite.browser.data.VaultFileId
import dev.antite.browser.data.VaultFolderId
import dev.antite.browser.l10n.T
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DialogsTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun itemRunsItsActionBeforeTheDialogCloses() {
        val calls = mutableListOf<String>()
        rule.setContent {
            AntiteTheme(true, false) {
                ItemsDialog("Войти как", listOf(DialogButton("alice") { calls += "select" })) { calls += "close" }
            }
        }
        rule.onNodeWithText("alice").performClick()
        assertEquals(listOf("select", "close"), calls)
    }

    @Test
    fun vaultPickerKeepsSelectionAcrossFoldersAndSearchInALargeGrid() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val vault = MediaVault.get(context)
        val folder = MediaVault.Folder(VaultFolderId(1), "Receipts")
        val root = MediaVault.Item(VaultFileId(2), "First.pdf", "application/pdf", 1, 0, "")
        val nested = root.copy(id = VaultFileId(3), name = "Nested.pdf", folder = folder.id)
        val many = (10L..100L).map { root.copy(id = VaultFileId(it), name = "Document-$it.pdf") }
        var picked = emptyList<MediaVault.Item>()
        var closed = false
        val dialog = UiDialog.VaultFiles(listOf(root, nested) + many, listOf(folder), true, {}, { picked = it }, {})
        rule.setContent { AntiteTheme(true, false) { VaultFilesDialog(vault, dialog) { closed = true } } }

        rule.onNodeWithText("First.pdf").performClick()
        rule.onNodeWithText("Receipts").performClick()
        rule.onNodeWithText("Nested.pdf").performClick()
        rule.onNodeWithContentDescription(T.actionBack).performClick()
        rule.onNodeWithContentDescription(T.librarySearch).performClick()
        rule.onNode(hasSetTextAction()).performTextInput("Document-100")
        rule.onNodeWithContentDescription(T.uploadShowList).performClick()
        rule.onNodeWithText("Document-100.pdf").performClick()
        rule.onNodeWithText(T.actionOpen).performClick()

        assertEquals(listOf(root, nested, many.last()), picked)
        assertEquals(true, closed)
    }
}
