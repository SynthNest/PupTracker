package com.puptracker.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.appwidget.AppWidgetManager;
import android.os.Bundle;

import org.json.JSONArray;
import org.json.JSONObject;

/** "Who should the paw click?" for one clicker widget (2.5.11). Just a list; nothing is sent from here. */
public class WidgetPickActivity extends Activity {
    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        final int widgetId = getIntent().getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID);
        JSONArray a = ClickerWidget.targets(this);
        final String[] ids = new String[a.length()], names = new String[a.length()];
        JSONObject now = ClickerWidget.target(this, widgetId);
        int checked = -1;
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            ids[i] = o == null ? "" : o.optString("id");
            names[i] = o == null ? "?" : o.optString("name", "Your pup");
            if (now != null && ids[i].equals(now.optString("id"))) checked = i;
        }
        AlertDialog.Builder b = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.widget_pick_title)
                .setOnCancelListener(d -> finish())
                .setNegativeButton(android.R.string.cancel, (d, w) -> finish());
        if (ids.length == 0) b.setMessage("Nobody to click yet. In Pup Tracker, the owner clicks their pup, and equals click each other.");
        else b.setSingleChoiceItems(names, checked, (d, w) -> {
            if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID) ClickerWidget.pick(this, widgetId, ids[w]);
            Widgets.updateAll(this);
            d.dismiss();
            finish();
        });
        b.show();
    }
}
