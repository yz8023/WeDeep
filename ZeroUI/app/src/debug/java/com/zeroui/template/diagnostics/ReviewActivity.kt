package com.zeroui.template.diagnostics

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import com.zeroui.kit.theme.ZeroTheme
import com.zeroui.kit.components.Text
import com.zeroui.template.ZeroApp
import com.zeroui.template.feature.wechat.*
import androidx.compose.ui.unit.dp

/** Debug-only UI review entry. Reads account snapshots already in the explicit workspace. */
class ReviewActivity : ComponentActivity() {
    // Deterministic debug-only DocumentsUI root; production export callback stays unmodified.
    override fun startActivityForResult(intent: android.content.Intent, requestCode: Int, options: Bundle?) {
        if(intent.action==android.content.Intent.ACTION_CREATE_DOCUMENT && this.intent.getBooleanExtra("saf_fixture_root",false)) {
            intent.setPackage("com.android.documentsui")
            intent.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                android.provider.DocumentsContract.buildDocumentUri("$packageName.review.documents","fixture"))
            intent.putExtra(android.content.Intent.EXTRA_TITLE,"${if(this.intent.getBooleanExtra("groups",false)) "groups" else "contacts"}.${intent.getStringExtra(android.content.Intent.EXTRA_TITLE)?.substringAfterLast('.').orEmpty()}")
        }
        super.startActivityForResult(intent,requestCode,options)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val hub = (application as ZeroApp).container.wechat
        val explicitAccount = intent.getStringExtra("account")?.takeIf { (it.startsWith("edit_ui_fixture_") || it.startsWith("saf_ui_fixture_")) && it in hub.workspace.accounts() }
        val account = explicitAccount ?: hub.workspace.accounts().firstOrNull { hub.workspace.readMeta(it)?.decryptedAt?.let { t -> t > 0 } == true }
        if (account != null) hub.select(account)
        setContent {
            ZeroTheme {
                var page by remember { mutableStateOf(intent.getStringExtra("page").orEmpty()) }
                when {
                    page == "verification" -> Text("正在校验隔离副本，请保留本测试窗口")
                    account == null -> Text("No verified account fixture")
                    page == "export" -> ContactExportScreen(account, intent.getBooleanExtra("groups", false)) { finish() }
                    page == "chat" -> ChatScreen(intent.getStringExtra("talker") ?: hub.db(account)?.sessions()?.firstOrNull()?.talker.orEmpty(),0L,{ finish() }, { route ->
                        if(route is com.zeroui.template.navigation.AppRoute.MediaGrid) page = "media:${route.talker}"
                    })
                    page.startsWith("media:") -> MediaGridScreen(page.substringAfter(':'),{ page = "chat" },{ route ->
                        if(route is com.zeroui.template.navigation.AppRoute.Chat) {
                            java.io.File(hub.workspace.base,"media-jump-review.json").writeText("""{"msgId":${route.focus},"talker_matches":${route.talker==intent.getStringExtra("talker")}}""")
                            page="chat-focus:${route.focus}"
                        }
                    })
                    page.startsWith("chat-focus:") -> ChatScreen(intent.getStringExtra("talker").orEmpty(),page.substringAfter(':').toLong(),{finish()},{})
                    page == "edit" -> ChatEditScreen(intent.getStringExtra("talker") ?: hub.db(account)?.sessions()?.firstOrNull()?.talker.orEmpty()) { finish() }
                    page == "accounts" -> AccountsScreen({ finish() }, { page = "account:$it" })
                    page.startsWith("account:") -> AccountDetailScreen(page.substringAfter(':')) { page = "accounts" }
                    else -> ContactsScreen(0.dp) { }
                }
            }
        }
    }
}
