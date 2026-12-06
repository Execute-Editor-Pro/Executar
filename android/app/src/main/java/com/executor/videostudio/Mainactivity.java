package com.executor.videostudio;

import android.os.Bundle;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(FastMediaPlugin.class);
        registerPlugin(GpuExportPlugin.class);
        super.onCreate(savedInstanceState);
    }
}