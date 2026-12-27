package com.sample.target;
import android.content.*; import android.database.Cursor; import android.net.Uri;
public class Prov extends ContentProvider {
    public boolean onCreate() { return true; }
    public Cursor query(Uri u, String[] a, String b, String[] c, String d) { return null; }
    public String getType(Uri u) { return "ok"; }
    public Uri insert(Uri u, ContentValues v) { return null; }
    public int delete(Uri u, String s, String[] a) { return 0; }
    public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
