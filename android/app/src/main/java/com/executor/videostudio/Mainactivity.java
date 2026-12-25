package com.executor.videostudio;

import android.os.Bundle;
import com.getcapacitor.BridgeActivity;
import java.io.File;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(FastMediaPlugin.class);
        registerPlugin(GpuExportPlugin.class);
        registerPlugin(WhisperLocalPlugin.class);
        super.onCreate(savedInstanceState);
        File otaDir = new File(getFilesDir(), "ota_www");
        if (new File(otaDir, "index.html").exists()) {
            getBridge().setServerBasePath(otaDir.getAbsolutePath());
        }
    }
}
