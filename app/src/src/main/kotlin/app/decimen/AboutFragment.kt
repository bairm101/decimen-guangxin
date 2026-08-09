package app.decimen

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import app.decimen.databinding.FragmentAboutBinding

class AboutFragment : Fragment() {

    private var _binding: FragmentAboutBinding? = null
    private val b get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentAboutBinding.inflate(inflater, container, false)
        return b.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        b.aboutVersion.text = "版本 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        b.btnSupport.setOnClickListener { openLink(SUPPORT_URL) }
        b.btnOpenSource.setOnClickListener { openLink(OPEN_SOURCE_URL) }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    private fun openLink(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://$url")))
        } catch (_: Exception) {
            Toast.makeText(requireContext(), "没有可用的浏览器", Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        const val SUPPORT_URL = "github.com/bashalarmistalt/decimen-optical-transfer"
        const val OPEN_SOURCE_URL = "github.com/bairm101/decimen-guangxin"
    }
}
