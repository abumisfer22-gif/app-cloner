package com.sample.target;
import android.app.Activity; import android.net.Uri; import android.os.Bundle; import android.util.Log; import android.widget.TextView;
public class Main extends Activity {
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        var p = getSharedPreferences("d", 0);
        int n = p.getInt("runs", 0) + 1; p.edit().putInt("runs", n).commit();
        String s = "pkg=" + getPackageName() + " app=" + getApplication().getClass().getSimpleName() + " runs=" + n
            + " ident=" + (getResources().getIdentifier("name", "string", getPackageName()) == R.string.name)
            + " prov=" + getContentResolver().getType(Uri.parse("content://" + getPackageName() + ".files/x"));
        Log.i("SAMPLE", s);
        TextView t = new TextView(this); t.setText(s); t.setPadding(40, 200, 40, 40); setContentView(t);
    }
}
