package com.mycloner.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.NumberPicker;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.Collator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

public class MainActivity extends Activity {
    private static final int MAX_AT_ONCE = 20;

    private static final class Item {
        ApplicationInfo info;
        String label;
        Drawable icon;
        /** Numbers of the installed clones; empty for a clone itself. */
        final TreeSet<Integer> clones = new TreeSet<>();
    }

    private static final class Result {
        final int session, status;
        final String message;

        Result(int session, int status, String message) {
            this.session = session;
            this.status = status;
            this.message = message;
        }
    }

    private final List<Item> apps = new ArrayList<>(), clones = new ArrayList<>(), shown = new ArrayList<>();
    private final BlockingQueue<Result> results = new LinkedBlockingQueue<>();
    private final Adapter adapter = new Adapter();
    private boolean showClones;
    private String query = "";
    private Button tabApps, tabClones;
    private TextView empty;
    private ProgressBar loading;
    private Thread worker;
    private AlertDialog progress;
    private TextView progressText;
    private int loadId;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) startActivity(confirm);
                return;
            }
            results.add(new Result(i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1), status,
                    i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)));
        }
    };

    /** The interface is Arabic only, so dialogs must be right-to-left whatever the phone language. */
    @Override
    protected void attachBaseContext(Context base) {
        Configuration c = new Configuration(base.getResources().getConfiguration());
        c.setLocale(new Locale("ar"));
        super.attachBaseContext(base.createConfigurationContext(c));
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        IntentFilter f = new IntentFilter(Cloner.ACTION_STATUS);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, f, RECEIVER_NOT_EXPORTED);
        else registerReceiver(receiver, f, null, null);
        setContentView(buildUi());
        selectTab(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (worker == null) load();
    }

    @Override
    protected void onDestroy() {
        if (worker != null) worker.interrupt();
        if (progress != null) progress.dismiss();
        unregisterReceiver(receiver);
        super.onDestroy();
    }

    // ---- screen ---------------------------------------------------------------------------

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        root.setOnApplyWindowInsetsListener((v, in) -> {
            v.setPadding(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(),
                    in.getSystemWindowInsetRight(), in.getSystemWindowInsetBottom());
            return in.consumeSystemWindowInsets();
        });

        TextView title = text(getString(R.string.app_name), 24, R.color.text);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(dp(20), dp(20), dp(20), dp(12));
        root.addView(title);

        EditText search = new EditText(this);
        search.setHint("ابحث عن تطبيق");
        search.setSingleLine();
        search.setTextSize(16);
        search.setBackground(round(R.color.card, 14));
        search.setPadding(dp(16), dp(12), dp(16), dp(12));
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                query = s.toString().trim().toLowerCase(Locale.ROOT);
                filter();
            }
        });
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, -2);
        sp.setMargins(dp(16), 0, dp(16), dp(10));
        root.addView(search, sp);

        LinearLayout tabs = new LinearLayout(this);
        tabs.setPadding(dp(12), 0, dp(12), dp(4));
        tabApps = tab("التطبيقات", false);
        tabClones = tab("نسخي", true);
        tabs.addView(tabApps, new LinearLayout.LayoutParams(0, dp(48), 1));
        tabs.addView(tabClones, new LinearLayout.LayoutParams(0, dp(48), 1));
        root.addView(tabs);

        loading = new ProgressBar(this);
        root.addView(loading, new LinearLayout.LayoutParams(-1, dp(48)));
        empty = text("", 16, R.color.sub);
        empty.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
        empty.setPadding(dp(32), dp(48), dp(32), 0);
        empty.setVisibility(View.GONE);
        root.addView(empty);

        ListView list = new ListView(this);
        list.setDivider(null);
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, pos, id) -> {
            Item it = shown.get(pos);
            if (showClones) cloneMenu(it);
            else createDialog(it);
        });
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        root.setFocusableInTouchMode(true);
        return root;
    }

    private Button tab(String label, boolean forClones) {
        Button b = new Button(this, null, android.R.attr.borderlessButtonStyle);
        b.setText(label);
        b.setTextSize(16);
        b.setOnClickListener(v -> selectTab(forClones));
        return b;
    }

    private void selectTab(boolean forClones) {
        showClones = forClones;
        for (Button b : new Button[]{tabApps, tabClones}) {
            boolean on = (b == tabClones) == forClones;
            b.setTextColor(getColor(on ? R.color.accent : R.color.sub));
            b.setTypeface(on ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            b.setSelected(on);
        }
        filter();
    }

    private void filter() {
        shown.clear();
        for (Item i : showClones ? clones : apps) {
            if (query.isEmpty() || i.label.toLowerCase(Locale.ROOT).contains(query)
                    || i.info.packageName.contains(query)) shown.add(i);
        }
        tabClones.setText(clones.isEmpty() ? "نسخي" : "نسخي (" + clones.size() + ")");
        empty.setText(showClones && clones.isEmpty()
                ? "لا توجد نسخ بعد.\nاختر تطبيقًا من تبويب «التطبيقات» لإنشاء أول نسخة."
                : "لا توجد نتائج");
        empty.setVisibility(shown.isEmpty() && loading.getVisibility() == View.GONE ? View.VISIBLE : View.GONE);
        adapter.notifyDataSetChanged();
    }

    private void load() {
        int id = ++loadId;
        PackageManager pm = getPackageManager();
        new Thread(() -> {
            List<Item> a = new ArrayList<>(), c = new ArrayList<>();
            Map<String, Item> byPkg = new HashMap<>();
            for (ApplicationInfo info : pm.getInstalledApplications(0)) {
                if (info.packageName.equals(getPackageName())) continue;
                boolean clone = Cloner.originalOf(info.packageName) != null;
                boolean system = (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                        && (info.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0;
                if (system || pm.getLaunchIntentForPackage(info.packageName) == null) continue;
                Item i = new Item();
                i.info = info;
                i.label = info.loadLabel(pm).toString();
                i.icon = info.loadIcon(pm);
                (clone ? c : a).add(i);
                byPkg.put(info.packageName, i);
            }
            for (Item i : c) {
                Item original = byPkg.get(Cloner.originalOf(i.info.packageName));
                if (original != null) original.clones.add(Cloner.numberOf(i.info.packageName));
            }
            Collator order = Collator.getInstance(new Locale("ar"));
            a.sort((x, y) -> order.compare(x.label, y.label));
            c.sort((x, y) -> order.compare(x.label, y.label));
            runOnUiThread(() -> {
                if (id != loadId) return;
                apps.clear();
                apps.addAll(a);
                clones.clear();
                clones.addAll(c);
                loading.setVisibility(View.GONE);
                filter();
            });
        }).start();
    }

    private final class Adapter extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int p) { return shown.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int pos, View v, ViewGroup parent) {
            if (v == null) v = row();
            Item i = shown.get(pos);
            ((ImageView) v.findViewById(android.R.id.icon)).setImageDrawable(i.icon);
            ((TextView) v.findViewById(android.R.id.text1)).setText(i.label);
            String sub = showClones ? "نسخة رقم " + Cloner.numberOf(i.info.packageName)
                    : i.clones.isEmpty() ? "لا توجد نسخ" : "عدد النسخ: " + i.clones.size();
            ((TextView) v.findViewById(android.R.id.text2)).setText(sub);
            return v;
        }
    }

    private View row() {
        LinearLayout outer = new LinearLayout(this);
        outer.setPadding(dp(16), dp(4), dp(16), dp(4));
        LinearLayout card = new LinearLayout(this);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(round(R.color.card, 14));
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        ImageView icon = new ImageView(this);
        icon.setId(android.R.id.icon);
        card.addView(icon, new LinearLayout.LayoutParams(dp(44), dp(44)));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPaddingRelative(dp(14), 0, 0, 0);
        TextView name = text("", 17, R.color.text);
        name.setId(android.R.id.text1);
        name.setSingleLine();
        name.setEllipsize(TextUtils.TruncateAt.END);
        TextView sub = text("", 14, R.color.sub);
        sub.setId(android.R.id.text2);
        col.addView(name);
        col.addView(sub);
        card.addView(col, new LinearLayout.LayoutParams(0, -2, 1));
        outer.addView(card, new LinearLayout.LayoutParams(-1, -2));
        return outer;
    }

    // ---- actions --------------------------------------------------------------------------

    private void createDialog(Item app) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        box.setPadding(dp(24), dp(12), dp(24), 0);
        box.addView(text("كم نسخة جديدة تريد؟", 16, R.color.text));
        NumberPicker count = new NumberPicker(this);
        count.setMinValue(1);
        count.setMaxValue(MAX_AT_ONCE);
        count.setWrapSelectorWheel(false);
        box.addView(count, new LinearLayout.LayoutParams(-1, dp(130)));
        box.addView(text("اسم النسخة (يضاف إليه رقمها)", 14, R.color.sub));
        EditText name = new EditText(this);
        name.setInputType(InputType.TYPE_CLASS_TEXT);
        name.setText(app.label);
        name.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        box.addView(name);
        TextView note = text("سيطلب منك أندرويد الموافقة على تثبيت كل نسخة. "
                + "بعض التطبيقات، كالبنوك، لا تعمل بعد استنساخها.", 13, R.color.sub);
        note.setPadding(0, dp(8), 0, 0);
        box.addView(note);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(box);

        new AlertDialog.Builder(this)
                .setTitle("استنساخ " + app.label)
                .setView(scroll)
                .setNegativeButton("إلغاء", null)
                .setPositiveButton("إنشاء", (d, w) -> {
                    count.clearFocus(); // commits a number typed by hand
                    String base = name.getText().toString().trim();
                    List<Integer> numbers = new ArrayList<>();
                    for (int n = 1; numbers.size() < count.getValue(); n++) {
                        if (!app.clones.contains(n)) numbers.add(n);
                    }
                    List<String> labels = new ArrayList<>();
                    for (int n : numbers) labels.add((base.isEmpty() ? app.label : base) + " " + n);
                    start(app.info, numbers, labels);
                })
                .show();
    }

    private void cloneMenu(Item clone) {
        String pkg = clone.info.packageName;
        new AlertDialog.Builder(this)
                .setTitle(clone.label)
                .setItems(new String[]{"فتح", "تحديث من التطبيق الأصلي", "حذف النسخة"}, (d, which) -> {
                    if (which == 0) {
                        Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
                        if (i != null) startActivity(i);
                    } else if (which == 1) {
                        try {
                            ApplicationInfo original = getPackageManager()
                                    .getApplicationInfo(Cloner.originalOf(pkg), 0);
                            start(original, List.of(Cloner.numberOf(pkg)), List.of(clone.label));
                        } catch (PackageManager.NameNotFoundException e) {
                            Toast.makeText(this, "التطبيق الأصلي غير مثبت", Toast.LENGTH_LONG).show();
                        }
                    } else {
                        startActivity(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg)));
                    }
                })
                .show();
    }

    private void start(ApplicationInfo app, List<Integer> numbers, List<String> labels) {
        if (worker != null) return;
        if (!getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(this)
                    .setTitle("يلزم إذن التثبيت")
                    .setMessage("اسمح لهذا التطبيق بتثبيت التطبيقات، ثم ارجع واضغط «إنشاء» مرة أخرى.")
                    .setNegativeButton("إلغاء", null)
                    .setPositiveButton("فتح الإعدادات", (d, w) -> startActivity(new Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName()))))
                    .show();
            return;
        }
        showProgress();
        worker = new Thread(() -> run(app, numbers, labels));
        worker.start();
    }

    private void run(ApplicationInfo app, List<Integer> numbers, List<String> labels) {
        int done = 0;
        String error = null;
        File dir = new File(getCacheDir(), "work");
        try {
            for (int k = 0; k < numbers.size(); k++) {
                String step = numbers.size() == 1 ? "" : " (" + (k + 1) + " من " + numbers.size() + ")";
                clear(dir);
                if (!dir.mkdirs()) throw new java.io.IOException("cache");
                status("جارٍ تجهيز " + labels.get(k) + step);
                List<File> apks = Cloner.build(this, app, numbers.get(k), labels.get(k), dir);
                status("بانتظار موافقتك على التثبيت" + step);
                int session = Cloner.install(this, Cloner.clonePackage(app.packageName, numbers.get(k)), apks);
                Result r;
                do r = results.take(); while (r.session != session);
                if (r.status == PackageInstaller.STATUS_FAILURE_ABORTED) break;
                if (r.status != PackageInstaller.STATUS_SUCCESS) {
                    error = "رفض أندرويد تثبيت النسخة.\n\n" + r.message;
                    break;
                }
                done++;
            }
        } catch (InterruptedException e) {
            // cancelled by the user
        } catch (Exception | OutOfMemoryError e) {
            android.util.Log.e("Cloner", "clone failed", e);
            error = "تعذّر إنشاء النسخة.\n\n" + e;
        } finally {
            clear(dir);
        }
        int finished = done;
        String failure = error;
        runOnUiThread(() -> {
            worker = null;
            if (isDestroyed()) return;
            progress.dismiss();
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            load();
            if (finished > 0) selectTab(true);
            if (failure != null) {
                new AlertDialog.Builder(this).setTitle("لم يكتمل الاستنساخ")
                        .setMessage((finished > 0 ? "نجح منها: " + finished + "\n" : "") + failure)
                        .setPositiveButton("حسنًا", null).show();
            } else {
                Toast.makeText(this, finished == 0 ? "أُلغيت العملية" : "تم تثبيت النسخ: " + finished,
                        Toast.LENGTH_LONG).show();
            }
        });
    }

    private void showProgress() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout box = new LinearLayout(this);
        box.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(24), dp(24), dp(24), dp(8));
        box.addView(new ProgressBar(this), new LinearLayout.LayoutParams(dp(40), dp(40)));
        progressText = text("", 16, R.color.text);
        progressText.setPaddingRelative(dp(16), 0, 0, 0);
        box.addView(progressText, new LinearLayout.LayoutParams(0, -2, 1));
        progress = new AlertDialog.Builder(this).setView(box).setCancelable(false)
                .setNegativeButton("إيقاف", (d, w) -> {
                    if (worker != null) worker.interrupt();
                }).show();
    }

    private void status(String s) {
        runOnUiThread(() -> progressText.setText(s));
    }

    private static void clear(File dir) {
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) f.delete();
        dir.delete();
    }

    private TextView text(String s, int size, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(getColor(color));
        t.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        return t;
    }

    private GradientDrawable round(int color, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(getColor(color));
        g.setCornerRadius(dp(radius));
        return g;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
