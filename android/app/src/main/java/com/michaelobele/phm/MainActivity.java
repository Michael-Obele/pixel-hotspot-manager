package com.michaelobele.phm;

import android.annotation.SuppressLint;
import android.os.Bundle;
import android.webkit.WebView;
import androidx.activity.EdgeToEdge;
import androidx.activity.OnBackPressedCallback;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        registerPlugin(PhmPlugin.class);
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);

        // Capacitor 9 has no App/backButton plugin: without this, Android's back
        // gesture finishes the activity from any WebView route. The dispatcher
        // also drives system predictive back animations on Android 14+.
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            @SuppressLint("JavascriptInterface")
            public void handleOnBackPressed() {
                WebView webView = getBridge().getWebView();
                if (webView == null) {
                    finish();
                    return;
                }
                // Ask the SvelteKit router if a route pop is possible.
                webView.evaluateJavascript(
                    "(function(){if(window.history.length>1 && window.location.pathname!=='/'){window.history.back();return true;}return false;})()",
                    value -> {
                        if (!"true".equals(value)) {
                            runOnUiThread(MainActivity.this::finish);
                        }
                    }
                );
            }
        });
    }
}
