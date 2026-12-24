package com.mycarbook.app;

import android.os.Bundle;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(PaymentListenerPlugin.class);
        registerPlugin(KiaOAuthPlugin.class);
        super.onCreate(savedInstanceState);
    }
}
