package com.shomer.attachmentfixture;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Exactly two synthetic, inert attachment payloads. Never opens caller-selected paths. */
public final class ShareProvider extends ContentProvider {
    private static final byte[] PDF = "%PDF-1.4\n%SHOMER-SYNTHETIC-SHARE\n%%EOF".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] DOC = new byte[] {80, 75, 3, 4, 0, 65, 0, 66, 67};
    private static String name(Uri uri) {
        String path = uri.getPath();
        if ("/fixture.pdf".equals(path)) return "fixture.pdf";
        if ("/fixture.docx".equals(path)) return "fixture.docx";
        throw new IllegalArgumentException("Unknown synthetic fixture");
    }
    private static byte[] bytes(Uri uri) { return name(uri).endsWith(".pdf") ? PDF : DOC; }
    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) {
        return name(uri).endsWith(".pdf") ? "application/pdf" :
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        if (projection == null) projection = new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(projection);
        Object[] values = new Object[projection.length];
        for (int i=0; i<projection.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(projection[i])) values[i]=name(uri);
            if (OpenableColumns.SIZE.equals(projection[i])) values[i]=bytes(uri).length;
        }
        cursor.addRow(values); return cursor;
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Read only");
        File file = new File(getContext().getCacheDir(), name(uri));
        try (FileOutputStream out = new FileOutputStream(file)) { out.write(bytes(uri)); }
        catch (IOException ex) { throw new FileNotFoundException(ex.toString()); }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
