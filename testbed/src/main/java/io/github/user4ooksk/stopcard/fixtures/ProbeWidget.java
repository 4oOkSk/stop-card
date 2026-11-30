package io.github.user4ooksk.stopcard.fixtures;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;
import android.content.ComponentName;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.widget.RemoteViews;
import java.util.Arrays;

/** A disposable widget for native role, broadcast and launcher PendingIntent checks. */
public class ProbeWidget extends AppWidgetProvider {
    @Override public void onReceive(Context context, Intent intent) {
        log(context, "received " + intent.getAction(), intent.getIntArrayExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS));
        super.onReceive(context, intent);
    }

    @Override public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
        log(context, "onUpdate", ids);
        update(context, manager, ids, "initial");
        Context app = context.getApplicationContext();
        new Handler(Looper.getMainLooper()).postDelayed(() ->
            update(app, manager, widgetIds(app), "automatic"), 5_000);
    }

    @Override public void onEnabled(Context context) {
        log(context, "onEnabled", widgetIds(context));
    }

    @Override public void onDeleted(Context context, int[] ids) {
        log(context, "onDeleted", ids);
    }

    @Override public void onDisabled(Context context) {
        log(context, "onDisabled", widgetIds(context));
    }

    private static int[] widgetIds(Context context) {
        return AppWidgetManager.getInstance(context).getAppWidgetIds(new ComponentName(context, ProbeWidget.class));
    }

    private static void log(Context context, String event, int[] ids) {
        long elapsed = SystemClock.elapsedRealtime();
        long processStarted = Process.getStartElapsedRealtime();
        Log.i("StopCardFixture", elapsed + " " + context.getPackageName() + " Widget " + event
            + " pid=" + Process.myPid() + " uid=" + Process.myUid()
            + " processStartElapsedMs=" + processStarted + " processAgeMs=" + (elapsed - processStarted)
            + " widgetIds=" + Arrays.toString(ids));
    }

    private void update(Context context, AppWidgetManager manager, int[] ids, String source) {
        for (int id : ids) {
            RemoteViews views = new RemoteViews(context.getPackageName(), R.layout.probe_widget);
            views.setTextViewText(R.id.widget_title, "Probe widget " + source + " " + SystemClock.elapsedRealtime());
            views.setOnClickPendingIntent(R.id.widget_title, PendingIntent.getActivity(context, id,
                new Intent(context, ProbeActivity.class).setAction(Intent.ACTION_VIEW),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            manager.updateAppWidget(id, views);
        }
        log(context, "refreshed " + source, ids);
    }
}
