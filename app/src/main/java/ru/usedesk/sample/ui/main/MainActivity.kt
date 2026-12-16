package ru.usedesk.sample.ui.main

import android.Manifest
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StrictMode
import android.os.StrictMode.VmPolicy
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.IdRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.databinding.DataBindingUtil
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavController
import androidx.navigation.fragment.NavHostFragment
import ru.usedesk.chat_gui.UsedeskOnClientTokenListener
import ru.usedesk.chat_gui.UsedeskOnDownloadListener
import ru.usedesk.chat_gui.UsedeskOnFileClickListener
import ru.usedesk.chat_gui.chat.UsedeskChatScreen
import ru.usedesk.chat_gui.showfile.UsedeskShowFileScreen
import ru.usedesk.chat_sdk.UsedeskChatSdk
import ru.usedesk.chat_sdk.entity.UsedeskFile
import ru.usedesk.common_gui.UsedeskOnFullscreenListener
import ru.usedesk.common_gui.UsedeskResourceManager
import ru.usedesk.common_gui.UsedeskSnackbar
import ru.usedesk.common_gui.onEachWithOld
import ru.usedesk.common_sdk.entity.UsedeskEvent
import ru.usedesk.common_sdk.entity.exceptions.UsedeskDataNotFoundException
import ru.usedesk.knowledgebase_gui.screen.UsedeskKnowledgeBaseScreen
import ru.usedesk.knowledgebase_gui.screen.UsedeskKnowledgeBaseScreen.DeepLink
import ru.usedesk.knowledgebase_gui.screen.UsedeskKnowledgeBaseTheme
import ru.usedesk.knowledgebase_gui.screen.UsedeskOnSupportClickListener
import ru.usedesk.knowledgebase_gui.screen.UsedeskOnWebUrlListener
import ru.usedesk.sample.ServiceLocator
import ru.usedesk.sample.databinding.ActivityMainBinding
import ru.usedesk.sample.model.configuration.entity.Configuration
import ru.usedesk.sample.service.CustomForegroundNotificationsService
import ru.usedesk.sample.ui.screens.configuration.ConfigurationScreen.IOnGoToSdkListener
import java.io.File
import java.io.FileOutputStream
import ru.usedesk.chat_gui.R as chatR
import ru.usedesk.common_gui.R as commonR
import ru.usedesk.sample.R as sampleR


class MainActivity : AppCompatActivity(),
    IOnGoToSdkListener,
    UsedeskOnSupportClickListener,
    UsedeskOnFileClickListener,
    UsedeskOnClientTokenListener,
    UsedeskOnDownloadListener,
    UsedeskOnFullscreenListener,
    UsedeskOnWebUrlListener {

    private val viewModel: MainViewModel by viewModels()

    private lateinit var binding: ActivityMainBinding
    private lateinit var navHostFragment: NavHostFragment
    private lateinit var navController: NavController

    private var permissionDownloadResult: ActivityResultLauncher<String>? = null

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            viewModel.downloads.finished(intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val materialComponents = viewModel.modelFlow.value.configuration.common.materialComponents
        when {
            materialComponents -> mapOf(
                chatR.style.Usedesk_Chat_Screen_Messages_Page to chatR.style.Chat_Screen_Messages_Page_MaterialComponents,
                chatR.style.Usedesk_Chat_Screen_Offline_Form_Page to chatR.style.Chat_Screen_Offline_Form_Page_MaterialComponents
            )
            else -> listOf(
                chatR.style.Usedesk_Chat_Screen_Messages_Page,
                chatR.style.Usedesk_Chat_Screen_Offline_Form_Page
            ).associateWith { it }
        }.forEach {
            UsedeskResourceManager.replaceResourceId(it.key, it.value)
        }
        val themeId = when {
            materialComponents -> sampleR.style.AppTheme_MaterialComponents
            else -> sampleR.style.AppTheme
        }
        setTheme(themeId)
        super.onCreate(savedInstanceState)
        AppCompatDelegate.setCompatVectorFromResourcesEnabled(true)
        StrictMode.setVmPolicy(VmPolicy.Builder().build())

        binding = DataBindingUtil.setContentView(
            this,
            sampleR.layout.activity_main
        )
        navHostFragment =
            supportFragmentManager.findFragmentById(sampleR.id.container) as NavHostFragment
        navController = navHostFragment.navController
        navController.addOnDestinationChangedListener { _, destination, _ ->
            if (destination.id != sampleR.id.dest_usedeskShowFileScreen) {
                viewModel.downloads.openedFile = null
            }
            if (destination.id == sampleR.id.dest_configurationScreen ||
                destination.id == sampleR.id.dest_usedeskKnowledgeBaseScreen
            ) viewModel.downloads.clear()
        }
        ContextCompat.registerReceiver(
            this,
            downloadReceiver,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED
        )

        viewModel.modelFlow.onEachWithOld(lifecycleScope) { old, new ->
            if (old?.configuration != new.configuration) {
                initUsedeskService(new.configuration)
            }
            if (old?.error != new.error) {
                new.error?.onError()
            }
            if (old?.goSdk != new.goSdk) {
                new.goSdk?.use {
                    navController.apply {
                        if (new.configuration.kb.withKb) {
                            val kbConfiguration = new.configuration.toKbConfiguration()
                            val kb = new.configuration.kb
                            val deepLink = when {
                                kb.article && kb.articleId != null -> DeepLink.Article(
                                    articleId = kb.articleId,
                                    noBackStack = kb.noBackStack
                                )
                                kb.category && kb.categoryId != null -> DeepLink.Category(
                                    categoryId = kb.categoryId,
                                    noBackStack = kb.noBackStack
                                )
                                kb.section && kb.sectionId != null -> DeepLink.Section(
                                    sectionId = kb.sectionId,
                                    noBackStack = kb.noBackStack
                                )
                                else -> null
                            }
                            UsedeskKnowledgeBaseTheme.provider = {
                                UsedeskKnowledgeBaseTheme(supportWindowInsets = true)
                            }
                            navigateSafe(
                                sampleR.id.dest_configurationScreen,
                                sampleR.id.action_configurationScreen_to_usedeskKnowledgeBaseScreen,
                                UsedeskKnowledgeBaseScreen.createBundle(
                                    configuration = kbConfiguration,
                                    withSupportButton = kb.withKbSupportButton,
                                    deepLink = deepLink,
                                )
                            )
                        } else {
                            navigateSafe(
                                sampleR.id.dest_configurationScreen,
                                sampleR.id.action_configurationScreen_to_usedeskChatScreen,
                                createChatScreenBundle(new.configuration)
                            )
                        }
                    }
                }
            }
        }
        permissionDownloadResult = registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { isGranted ->
            if (isGranted) {
                downloadFile()
            } else {
                viewModel.downloads.permissionDenied()
                val snackbarStyleId = UsedeskResourceManager.getResourceId(
                    commonR.style.Usedesk_Common_No_Permission_Snackbar
                )
                UsedeskResourceManager.StyleValues(
                    this,
                    snackbarStyleId
                ).apply {
                    UsedeskSnackbar.create(
                        binding.root,
                        getColor(commonR.attr.usedesk_background_color_1),
                        getString(commonR.attr.usedesk_text_1),
                        getColor(commonR.attr.usedesk_text_color_1),
                        getString(commonR.attr.usedesk_text_2),
                        getColor(commonR.attr.usedesk_text_color_2)
                    ).show()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onPostResume() {
        super.onPostResume()
        if (intent.action != ACTION_OPEN_CHAT) return
        intent.action = null

        if (navController.currentDestination?.id == sampleR.id.dest_usedeskChatScreen) return
        if (navController.popBackStack(sampleR.id.dest_usedeskChatScreen, false)) return

        val configuration = viewModel.modelFlow.value.configuration
        if (!configuration.toChatConfiguration().validate().isAllValid()) {
            Toast.makeText(this, "Invalid configuration", Toast.LENGTH_SHORT).show()
            return
        }
        navController.navigate(
            sampleR.id.dest_usedeskChatScreen,
            createChatScreenBundle(configuration)
        )
    }

    override fun onDestroy() {
        super.onDestroy()

        unregisterReceiver(downloadReceiver)
        permissionDownloadResult?.unregister()
        permissionDownloadResult = null
    }

    private fun downloadFile() {
        viewModel.downloads.start { url, name ->
            try {
                val uri = url.toUri()
                val id = when (uri.scheme) {
                    ContentResolver.SCHEME_FILE,
                    ContentResolver.SCHEME_CONTENT -> contentResolver.openInputStream(uri)
                        .use { inputStream ->
                            if (inputStream == null) {
                                throw UsedeskDataNotFoundException("Can't read file: $url")
                            }
                            val outputPath = Environment.getExternalStoragePublicDirectory(
                                Environment.DIRECTORY_DOWNLOADS
                            )
                            var outputFile = File(outputPath, name)
                            val fileName = outputFile.nameWithoutExtension
                            val fileExtension = outputFile.extension
                            var count = 0
                            while (outputFile.exists()) {
                                count++
                                var name = "$fileName $count"
                                if (name.length - fileExtension.length > 254) {
                                    name = "${fileName.hashCode()} $count"
                                }
                                if (fileExtension.isNotEmpty()) {
                                    name = "$name.${outputFile.extension}"
                                }

                                outputFile = File(outputPath, name)
                            }
                            FileOutputStream(outputFile).use(inputStream::copyTo)
                            null
                        }
                    else -> ServiceLocator.instance.downloadManager.enqueue(
                        DownloadManager.Request(uri)
                            .setAllowedNetworkTypes(DownloadManager.Request.NETWORK_WIFI or DownloadManager.Request.NETWORK_MOBILE)
                            .setTitle(name)
                            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                            .setAllowedOverMetered(true)
                            .setAllowedOverRoaming(false)
                            .setDestinationInExternalPublicDir(
                                Environment.DIRECTORY_DOWNLOADS,
                                name
                            )
                    )
                }
                fileToast(sampleR.string.download_started, name)
                id
            } catch (e: Exception) {
                fileToast(sampleR.string.download_failed, name)
                null
            }
        }
    }

    override fun onWebUrl(url: String) {
        val browserIntent = Intent(Intent.ACTION_VIEW, url.toUri())
        startActivity(browserIntent)
    }

    override fun onDownload(url: String, name: String) {
        viewModel.downloads.prepare(url, name)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            permissionDownloadResult?.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }

        downloadFile()
    }

    private fun fileToast(descriptionId: Int, name: String) {
        val description = resources.getString(descriptionId)
        Toast.makeText(this, "$description:\n${name}", Toast.LENGTH_SHORT).show()
    }

    private fun UsedeskEvent<String>.onError() = use { text: String? ->
        Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
    }

    @Suppress("DEPRECATION")
    private fun initUsedeskService(configuration: Configuration) {
        UsedeskChatSdk.setNotificationsServiceFactory(
            when {
                configuration.chat.foregroundService -> CustomForegroundNotificationsService.Factory()
                else -> null
            }
        )
    }

    override fun getFullscreenLayout() = binding.lFullscreen

    override fun onFullscreenChanged(fullscreen: Boolean) = fullscreenMode(fullscreen)

    override fun onFileClick(usedeskFile: UsedeskFile) {
        viewModel.downloads.openedFile = usedeskFile
        navController.navigateSafe(
            sampleR.id.dest_usedeskChatScreen,
            sampleR.id.action_usedeskChatScreen_to_usedeskShowFileScreen,
            UsedeskShowFileScreen.createBundle(
                usedeskFile = usedeskFile,
                supportWindowInsets = true,
            )
        )
    }

    override fun onSupportClick() {
        navController.navigateSafe(
            sampleR.id.dest_usedeskKnowledgeBaseScreen,
            sampleR.id.action_usedeskKnowledgeBaseScreen_to_usedeskChatScreen,
            createChatScreenBundle(viewModel.modelFlow.value.configuration)
        )
    }

    private fun createChatScreenBundle(configuration: Configuration): Bundle {
        val chat = configuration.chat
        val chatConfiguration = configuration.toChatConfiguration()
        val agentMessageStyle = when {
            chat.customRating -> if (chat.adaptiveTimePadding) {
                sampleR.style.Custom_Chat_Message_Text_Agent_AdaptiveRating
            } else {
                sampleR.style.Custom_Chat_Message_Text_Agent_Rating
            }
            chat.adaptiveTimePadding -> sampleR.style.Custom_Chat_Message_Text_Agent
            else -> chatR.style.Usedesk_Chat_Message_Text_Agent
        }
        val clientMessageStyle = if (chat.adaptiveTimePadding) {
            sampleR.style.Custom_Chat_Message_Text_Client
        } else {
            chatR.style.Usedesk_Chat_Message_Text_Client
        }
        mapOf(
            chatR.style.Usedesk_Chat_Message_Text_Agent to agentMessageStyle,
            chatR.style.Usedesk_Chat_Message_Text_Client to clientMessageStyle
        ).forEach {
            UsedeskResourceManager.replaceResourceId(it.key, it.value)
        }
        return UsedeskChatScreen.createBundle(
            usedeskChatConfiguration = chatConfiguration,
            agentName = chat.customAgentName.ifEmpty { null },
            rejectedFileExtensions = REJECTED_FILE_TYPES,
            messagesDateFormat = chat.messagesDateFormat.ifEmpty { null },
            messageTimeFormat = chat.messageTimeFormat.ifEmpty { null },
            groupAgentMessages = chat.groupAgentMessages,
            adaptiveTextMessageTimePadding = chat.adaptiveTimePadding,
            supportWindowInsets = true,
        )
    }

    override fun goToSdk(configuration: Configuration) = viewModel.goSdk(configuration)

    override fun onClientToken(clientToken: String) = viewModel.onClientToken(clientToken)

    private fun fullscreenMode(enable: Boolean) {
        WindowCompat.getInsetsController(window, binding.root).run {
            systemBarsBehavior = if (enable) {
                hide(WindowInsetsCompat.Type.systemBars())
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                show(WindowInsetsCompat.Type.systemBars())
                WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            }
        }
    }

    companion object {
        const val ACTION_OPEN_CHAT = "ru.usedesk.sample.action.OPEN_CHAT"
        private val REJECTED_FILE_TYPES = listOf("apk", "jar", "dex", "so", "aab")
    }
}

fun NavController.navigateSafe(
    @IdRes startId: Int,
    @IdRes actionId: Int,
    args: Bundle? = null
) {
    if (currentDestination?.id == startId) {
        navigate(actionId, args)
    }
}
