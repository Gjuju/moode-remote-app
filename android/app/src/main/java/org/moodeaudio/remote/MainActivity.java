package org.moodeaudio.remote;

import android.view.KeyEvent;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.PluginHandle;
import org.moodeaudio.remote.webview.MoodeWebViewPlugin;

public class MainActivity extends BridgeActivity {

    /** Hardware volume keys drive moOde's volume while the moOde UI is displayed. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        PluginHandle handle = getBridge() == null ? null : getBridge().getPlugin("MoodeWebView");
        if (handle != null && handle.getInstance() instanceof MoodeWebViewPlugin plugin && plugin.handleKeyEvent(event)) {
            return true;
        }
        return super.dispatchKeyEvent(event);
    }
}
