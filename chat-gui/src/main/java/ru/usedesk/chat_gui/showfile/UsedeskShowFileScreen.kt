package ru.usedesk.chat_gui.showfile

import android.content.ClipData
import android.content.ContentResolver
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.net.toUri
import androidx.fragment.app.FragmentManager
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.NavHostFragment
import eightbitlab.com.blurview.BlurView
import eightbitlab.com.blurview.RenderEffectBlur
import eightbitlab.com.blurview.RenderScriptBlur
import ru.usedesk.chat_gui.UsedeskOnDownloadListener
import ru.usedesk.chat_sdk.entity.UsedeskFile
import ru.usedesk.common_gui.UsedeskBinding
import ru.usedesk.common_gui.UsedeskFragment
import ru.usedesk.common_gui.UsedeskResourceManager
import ru.usedesk.common_gui.hideKeyboard
import ru.usedesk.common_gui.inflateItem
import ru.usedesk.common_gui.insetsAsPaddings
import ru.usedesk.common_gui.showImage
import ru.usedesk.common_gui.showInstead
import ru.usedesk.common_gui.visibleGone
import ru.usedesk.chat_gui.R as chatR

class UsedeskShowFileScreen : UsedeskFragment() {
    private val viewModel: ShowFileViewModel by viewModels()

    private lateinit var binding: Binding

    private var toolbarAlpha = 1f
    private var bottomAlpha = 1f

    private lateinit var downloadStatusStyleValues: UsedeskResourceManager.StyleValues

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ) = inflateItem(
        inflater,
        container,
        chatR.layout.usedesk_screen_show_file,
        chatR.style.Usedesk_Chat_Show_File,
        ::Binding
    ).apply {
        binding = this

        downloadStatusStyleValues = binding.styleValues
            .getStyleValues(chatR.attr.usedesk_chat_show_file_download_status_toast)

        binding.ivBack.setOnClickListener {
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }

        binding.ivShare.setOnClickListener { onShareFile(viewModel.modelFlow.value.file) }

        binding.ivDownload.setOnClickListener {
            viewModel.modelFlow.value.file?.let { file ->
                findParent<UsedeskOnDownloadListener>()?.onDownload(
                    file.content,
                    file.name
                )
            }
        }

        binding.ivError.setOnClickListener { viewModel.onRetryPreview() }

        val supportWindowInsets = argsGetBoolean(SUPPORT_WINDOW_INSETS, false)
        binding.lToolbar.run {
            if (supportWindowInsets) {
                insetsAsPaddings(ignoreNavigationBar = true, ignoreIme = true)
            }
            toolbarAlpha = alpha
            setBlur()
        }

        binding.lBottom.run {
            if (supportWindowInsets) {
                insetsAsPaddings(ignoreStatusBar = true, ignoreIme = true)
            }
            bottomAlpha = alpha
            setBlur()
        }
    }.rootView

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        hideKeyboard(binding.rootView)

        argsGetParcelable<UsedeskFile>(FILE_KEY)?.let(viewModel::setFile)

        viewModel.modelFlow.onEachWithOld { old, new ->
            if (new.close != null) return@onEachWithOld closeIfRemoved()
            if (old?.file != new.file ||
                old?.error != new.error && !new.error
            ) {
                if (new.file != null) {
                    if (new.file.isImage()) {
                        showInstead(binding.lImage, binding.lFile, true)

                        binding.tvTitle.text = new.file.name
                        binding.ivImage.setOnClickListener {
                            viewModel.onImageClick()
                        }
                        binding.ivImage.showImage(
                            new.file.content,
                            vLoading = binding.pbLoading,
                            vError = binding.ivError,
                            onSuccess = { viewModel.onLoaded(true) },
                            onError = { viewModel.onLoaded(false) }
                        )
                    } else {
                        showInstead(binding.lImage, binding.lFile, false)

                        binding.tvFileName.text = new.file.name
                        binding.tvFileSize.text = new.file.size
                        viewModel.onLoaded(true)
                    }
                }
            }
            if (old?.error != new.error) {
                onError(new.error)
            }
            if (old?.panelShow != new.panelShow) {
                val animated = old != null
                binding.lToolbar.fadeVisibility(new.panelShow, animated, toolbarAlpha)
                binding.lBottom.fadeVisibility(new.panelShow, animated, bottomAlpha)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        closeIfRemoved()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && isResumed) closeIfRemoved()
    }

    private fun closeIfRemoved() {
        val close = viewModel.modelFlow.value.close ?: return
        val currentView = view ?: return
        currentView.post {
            if (view !== currentView || !isResumed || !isVisible) return@post
            val manager = parentFragmentManager
            if (manager.isStateSaved || manager.fragments.lastOrNull { it.isVisible } !== this) return@post
            val host = parentFragment as? NavHostFragment
            val entry = if (manager.backStackEntryCount > 0) {
                manager.getBackStackEntryAt(manager.backStackEntryCount - 1)
            } else null
            when {
                host != null && manager.primaryNavigationFragment !== this -> return@post
                host?.navController?.previousBackStackEntry != null ->
                    close.use { host.navController.popBackStack() }
                host == null && entry?.name == javaClass.name ->
                    close.use { manager.popBackStack(entry.id, FragmentManager.POP_BACK_STACK_INCLUSIVE) }
                else -> showRemovedFile()
            }
        }
    }

    private fun showRemovedFile() {
        showInstead(binding.lImage, binding.lFile, false)
        binding.tvTitle.text = null
        binding.tvFileName.setText(chatR.string.usedesk_message_deleted)
        binding.tvFileSize.text = null
        binding.lBottom.fadeVisibility(false, false, bottomAlpha)
        binding.lToolbar.fadeVisibility(true, false, toolbarAlpha)
    }

    private fun View.fadeVisibility(show: Boolean, animated: Boolean, shownAlpha: Float) {
        animate().cancel()
        val duration = resources.getInteger(android.R.integer.config_shortAnimTime).toLong()
        when {
            !animated -> {
                alpha = when {
                    show -> shownAlpha
                    else -> 0f
                }
                visibility = visibleGone(show)
            }
            show -> {
                if (visibility != View.VISIBLE) alpha = 0f
                visibility = View.VISIBLE
                animate().alpha(shownAlpha).setDuration(duration).start()
            }
            else -> animate()
                .alpha(0f)
                .setDuration(duration)
                .withEndAction { visibility = View.GONE }
                .start()
        }
    }

    private fun BlurView.setBlur() {
        val algorithm = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> RenderEffectBlur()
            else -> @Suppress("DEPRECATION") RenderScriptBlur(context)
        }
        setupWith(binding.rootView as ViewGroup, algorithm)
            .setFrameClearDrawable(background)
            .setBlurRadius(16f)
    }

    private fun onError(error: Boolean?) {
        showInstead(binding.ivError, binding.ivImage, error == true)
    }

    private fun onShareFile(usedeskFile: UsedeskFile?) {
        if (usedeskFile != null) {
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = usedeskFile.type
                val uri = usedeskFile.content.toUri()
                when (uri.scheme) {
                    ContentResolver.SCHEME_FILE,
                    ContentResolver.SCHEME_CONTENT -> {
                        val providerUri = uri.toProviderUri()
                        clipData = ClipData.newRawUri("", providerUri)
                        putExtra(Intent.EXTRA_STREAM, providerUri)
                        setDataAndType(providerUri, usedeskFile.type)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    else -> putExtra(Intent.EXTRA_TEXT, usedeskFile.content)
                }
            }
            val chooserShareIntent = Intent.createChooser(shareIntent, null)
            startActivity(chooserShareIntent)
        }
    }

    companion object {
        private const val FILE_KEY = "fileKey"
        private const val SUPPORT_WINDOW_INSETS = "supportWindowInsets"

        @JvmStatic
        fun newInstance(
            usedeskFile: UsedeskFile,
            supportWindowInsets: Boolean = false,
        ) = UsedeskShowFileScreen().apply {
            arguments = createBundle(
                usedeskFile = usedeskFile,
                supportWindowInsets = supportWindowInsets,
            )
        }

        @JvmStatic
        fun createBundle(
            usedeskFile: UsedeskFile,
            supportWindowInsets: Boolean = false,
        ) = Bundle().apply {
            putParcelable(FILE_KEY, usedeskFile)
            putBoolean(SUPPORT_WINDOW_INSETS, supportWindowInsets)
        }
    }

    internal class Binding(rootView: View, defaultStyleId: Int) :
        UsedeskBinding(rootView, defaultStyleId) {
        val lToolbar: BlurView = rootView.findViewById(chatR.id.l_toolbar)
        val lBottom: BlurView = rootView.findViewById(chatR.id.l_bottom)
        val lImage: ViewGroup = rootView.findViewById(chatR.id.l_image)
        val lFile: ViewGroup = rootView.findViewById(chatR.id.l_file)
        val pbLoading: ProgressBar = rootView.findViewById(chatR.id.pb_loading)
        val ivBack: ImageView = rootView.findViewById(chatR.id.iv_back)
        val ivShare: ImageView = rootView.findViewById(chatR.id.iv_share)
        val ivError: ImageView = rootView.findViewById(chatR.id.iv_error)
        val ivImage: ImageView = rootView.findViewById(chatR.id.iv_image)
        val tvTitle: TextView = rootView.findViewById(chatR.id.tv_title)
        val tvFileName: TextView = rootView.findViewById(chatR.id.tv_file_name)
        val tvFileSize: TextView = rootView.findViewById(chatR.id.tv_file_size)
        val ivDownload: ImageView = rootView.findViewById(chatR.id.iv_download)
    }
}