package com.shomer.attachmentfixture;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import java.util.ArrayList;

/** External app UID, grants read access using Android's real share contract. No network. */
public final class ShareActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Uri pdf = Uri.parse("content://com.shomer.attachmentfixture.files/fixture.pdf");
        Uri doc = Uri.parse("content://com.shomer.attachmentfixture.files/fixture.docx");
        boolean multiple = getIntent().getBooleanExtra("multiple", false);
        Intent intent = new Intent(multiple ? Intent.ACTION_SEND_MULTIPLE : Intent.ACTION_SEND)
                .setType(multiple ? "*/*" : "application/pdf")
                .setPackage("com.shomer.messages")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        ClipData clip = ClipData.newRawUri("Synthetic PDF", pdf);
        if (multiple) {
            ArrayList<Uri> files = new ArrayList<>();
            files.add(pdf); files.add(doc);
            clip.addItem(new ClipData.Item(doc));
            intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, files);
        } else {
            intent.putExtra(Intent.EXTRA_STREAM, pdf);
        }
        intent.setClipData(clip);
        startActivity(intent);
        finish();
    }
}
