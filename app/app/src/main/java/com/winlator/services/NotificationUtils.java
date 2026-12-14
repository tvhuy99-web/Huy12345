package com.winlator.services;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import androidx.core.app.NotificationCompat;
import com.winlator.R;
import com.winlator.MainActivity;
import com.winlator.core.LocaleHelper;
import java.lang.ref.WeakReference;

public class NotificationUtils {
    private static final String CHANNEL_ID = "winlator_foreground_service";

    private final Context context;
    private final NotificationManager notificationManager;

    private static volatile WeakReference<NotificationUtils> instance;
    public static NotificationUtils getInstance(Context ctx) {
        NotificationUtils inst = instance != null ? instance.get() : null;
        if (inst == null) {
            synchronized (NotificationUtils.class) {
                inst = instance != null ? instance.get() : null;
                if (inst == null) {
                    inst = new NotificationUtils(ctx.getApplicationContext());
                    instance = new WeakReference<>(inst);
                }
            }
        }
        return inst;
    }

    public NotificationUtils(Context context) {
        Context applicationContext = context == null ? null : context.getApplicationContext();
        this.context = applicationContext == null ? null : LocaleHelper.setSystemLocale(applicationContext);
        this.notificationManager = (NotificationManager) (this.context == null ? null : this.context.getSystemService(Context.NOTIFICATION_SERVICE));
        createNotificationChannel();
    }

    public void notify(int id, String content) {
        notify(id, content, context.getString(R.string.app_name));
    }

    public void notify(int id, String content, String title) {
        notify(id, content, title, null, null);
    }

    public void notify(int id, String content, String title, Class<?> serviceClass, String exitAction) {
        Notification notification = createForegroundNotification(content, title, serviceClass, exitAction, MainActivity.class);
        notificationManager.notify(id, notification);
    }

    public void notify(int id, Notification notification) {
        notificationManager.notify(id, notification);
    }

    public void cancel(int id) {
        notificationManager.cancel(id);
    }

    public Notification createForegroundNotification(String content, String title, Class<?> serviceClass, String exitAction, Class<?> targetActivity) {
        Intent intent = new Intent(context, targetActivity);
        intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);

        PendingIntent pendingIntent = PendingIntent.getActivity(
                context, 0, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
        );

        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(content)
                .setSmallIcon(R.drawable.icon_notification)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setAutoCancel(false)
                .setOngoing(true)
                .setContentIntent(pendingIntent);

        if (serviceClass != null && exitAction != null) {
            Intent stopIntent = new Intent(context, serviceClass);
            stopIntent.setAction(exitAction);
            PendingIntent stopPendingIntent = PendingIntent.getForegroundService(
                    context, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE
            );
            builder.addAction(0, context.getString(R.string.exit), stopPendingIntent);
        }

        return builder.build();
    }

    public Notification createForegroundNotification(String content, String title, Class<?> serviceClass, String exitAction) {
        return createForegroundNotification(content, title, serviceClass, exitAction, MainActivity.class);
    }

    public Notification createForegroundNotification(String content, String title) {
        return createForegroundNotification(content, title, null, null, MainActivity.class);
    }

    public void createNotificationChannel(Context context, String channelId, String name, int importance, String desc) {
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel channel = nm.getNotificationChannel(channelId);
            if (channel == null) {
                channel = new NotificationChannel(channelId, name, importance);
                channel.setShowBadge(false);
                channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            }
            else channel.setName(name);
            if (desc != null && !desc.isEmpty()) {
                channel.setDescription(desc);
            }
            nm.createNotificationChannel(channel);
        }
    }

    public void createNotificationChannel(Context context, String channelId, String name, int importance) {
        createNotificationChannel(context, channelId, name, importance, "");
    }

    public void createNotificationChannel() {
        createNotificationChannel(
                context,
                CHANNEL_ID,
                context.getString(R.string.foreground_service_channel_name),
                NotificationManager.IMPORTANCE_LOW,
                context.getString(R.string.fgs_notification_channel_desc)
        );
    }

    public static int generateNotificationId(Context context, String notificationIDName) {
        String contextKey = context.getPackageName() + notificationIDName;
        return contextKey.hashCode() & 0x7FFFFFFF;
    }
}





