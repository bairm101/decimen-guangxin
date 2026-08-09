package app.decimen

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import app.decimen.databinding.ActivityMainBinding
import app.decimen.receive.ReceiverFragment
import app.decimen.send.SenderFragment

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var currentTag: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_send -> {
                    showFragment("send")
                    true
                }
                R.id.nav_receive -> {
                    showFragment("receive")
                    true
                }
                R.id.nav_about -> {
                    showFragment("about")
                    true
                }
                else -> false
            }
        }
        if (savedInstanceState == null) {
            binding.bottomNav.selectedItemId = R.id.nav_send
        } else {
            currentTag = savedInstanceState.getString("current_tag")
        }
    }

    override fun onSaveInstanceState(outState: android.os.Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("current_tag", currentTag)
    }

    private fun showFragment(tag: String) {
        if (currentTag == tag) return
        val fm = supportFragmentManager
        val tx = fm.beginTransaction()
        currentTag?.let { old ->
            fm.findFragmentByTag(old)?.let { tx.detach(it) }
        }
        val existing = fm.findFragmentByTag(tag)
        if (existing == null) {
            val fragment = when (tag) {
                "receive" -> ReceiverFragment()
                "about" -> AboutFragment()
                else -> SenderFragment()
            }
            tx.add(R.id.container, fragment, tag)
        } else {
            tx.attach(existing)
        }
        tx.commitAllowingStateLoss()
        currentTag = tag
    }
}
