package com.rexy.knowme.watchtest;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.health.connect.HealthConnectException;
import android.health.connect.HealthConnectManager;
import android.health.connect.HealthPermissions;
import android.health.connect.ReadRecordsRequestUsingFilters;
import android.health.connect.ReadRecordsResponse;
import android.health.connect.TimeInstantRangeFilter;
import android.health.connect.datatypes.ActiveCaloriesBurnedRecord;
import android.health.connect.datatypes.ExerciseSessionRecord;
import android.health.connect.datatypes.HeartRateRecord;
import android.health.connect.datatypes.HeartRateVariabilityRmssdRecord;
import android.health.connect.datatypes.OxygenSaturationRecord;
import android.health.connect.datatypes.Record;
import android.health.connect.datatypes.RespiratoryRateRecord;
import android.health.connect.datatypes.RestingHeartRateRecord;
import android.health.connect.datatypes.SkinTemperatureRecord;
import android.health.connect.datatypes.SleepSessionRecord;
import android.health.connect.datatypes.StepsRecord;
import android.os.Build;
import android.os.OutcomeReceiver;
import android.util.Log;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** Only reports whether an authorized Health Connect query returned a record. */
final class HistoryProbe {
    private static final String[] BASE_NAMES = {
        "睡眠", "血氧", "心率", "静息心率", "心率变异", "步数", "运动", "活动热量", "呼吸频率"
    };

    static String[] permissions() {
        if (Build.VERSION.SDK_INT >= 35) {
            return new String[] {
                HealthPermissions.READ_SLEEP, HealthPermissions.READ_OXYGEN_SATURATION,
                HealthPermissions.READ_HEART_RATE, HealthPermissions.READ_RESTING_HEART_RATE,
                HealthPermissions.READ_HEART_RATE_VARIABILITY, HealthPermissions.READ_STEPS,
                HealthPermissions.READ_EXERCISE, HealthPermissions.READ_ACTIVE_CALORIES_BURNED,
                HealthPermissions.READ_RESPIRATORY_RATE, HealthPermissions.READ_SKIN_TEMPERATURE
            };
        }
        return new String[] {
            HealthPermissions.READ_SLEEP, HealthPermissions.READ_OXYGEN_SATURATION,
            HealthPermissions.READ_HEART_RATE, HealthPermissions.READ_RESTING_HEART_RATE,
            HealthPermissions.READ_HEART_RATE_VARIABILITY, HealthPermissions.READ_STEPS,
            HealthPermissions.READ_EXERCISE, HealthPermissions.READ_ACTIVE_CALORIES_BURNED,
            HealthPermissions.READ_RESPIRATORY_RATE
        };
    }

    static String[] missingPermissions(Context context) {
        String[] all = permissions();
        List<String> missing = new ArrayList<>();
        for (String perm : all) {
            if (context.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
                missing.add(perm);
            }
        }
        return missing.toArray(new String[0]);
    }

    static int grantedCount(Context context) {
        String[] all = permissions();
        int count = 0;
        for (String perm : all) {
            if (context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) {
                count++;
            }
        }
        return count;
    }

    static boolean isServiceAvailable(Context context) {
        if (Build.VERSION.SDK_INT < 34) return false;
        try {
            return Api34.hasManager(context);
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    static Intent managePermissionsIntent(Context context) {
        if (Build.VERSION.SDK_INT < 34) return null;
        try {
            Intent intent = new Intent(HealthConnectManager.ACTION_MANAGE_HEALTH_PERMISSIONS)
                .putExtra(Intent.EXTRA_PACKAGE_NAME, context.getPackageName());
            if (intent.resolveActivity(context.getPackageManager()) != null) {
                return intent;
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        return null;
    }

    static void run(Activity activity, Consumer<String> done) {
        activity.getMainExecutor().execute(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            if (Build.VERSION.SDK_INT >= 34) {
                try {
                    Query query = new Query(activity, done);
                    if (query.manager != null) {
                        Log.i("KnowMeProbe", "history started granted="
                            + grantedCount(activity) + "/" + permissions().length
                            + " manageUi=" + (managePermissionsIntent(activity) != null));
                        query.next();
                        return;
                    }
                } catch (RuntimeException | LinkageError e) {
                    Log.i("KnowMeProbe", "history unavailable: " + e.getClass().getSimpleName());
                }
            }
            String[] names = names();
            StringBuilder unavailable = new StringBuilder();
            for (String name : names) unavailable.append(name).append("  服务不可用\n");
            Log.i("KnowMeProbe", "history: service_unavailable");
            done.accept(unavailable.toString().trim());
        });
    }

    private static String[] names() {
        if (Build.VERSION.SDK_INT >= 35) {
            String[] extended = new String[BASE_NAMES.length + 1];
            System.arraycopy(BASE_NAMES, 0, extended, 0, BASE_NAMES.length);
            extended[BASE_NAMES.length] = "皮肤温度";
            return extended;
        }
        return BASE_NAMES;
    }

    private static final class Api34 {
        static boolean hasManager(Context context) {
            return context.getSystemService(HealthConnectManager.class) != null;
        }
    }

    private static final class Query {
        private final Activity activity;
        private final Consumer<String> done;
        private final HealthConnectManager manager;
        private final String[] names = names();
        private final String[] required = permissions();
        private final Class<?>[] types;
        private final TimeInstantRangeFilter range;
        private final StringBuilder summary = new StringBuilder();
        private final StringBuilder logLine = new StringBuilder("history: ");
        private int index;

        Query(Activity activity, Consumer<String> done) {
            this.activity = activity;
            this.done = done;
            manager = activity.getSystemService(HealthConnectManager.class);
            if (Build.VERSION.SDK_INT >= 35) {
                types = new Class<?>[] {
                    SleepSessionRecord.class, OxygenSaturationRecord.class, HeartRateRecord.class,
                    RestingHeartRateRecord.class, HeartRateVariabilityRmssdRecord.class, StepsRecord.class,
                    ExerciseSessionRecord.class, ActiveCaloriesBurnedRecord.class, RespiratoryRateRecord.class,
                    SkinTemperatureRecord.class
                };
            } else {
                types = new Class<?>[] {
                    SleepSessionRecord.class, OxygenSaturationRecord.class, HeartRateRecord.class,
                    RestingHeartRateRecord.class, HeartRateVariabilityRmssdRecord.class, StepsRecord.class,
                    ExerciseSessionRecord.class, ActiveCaloriesBurnedRecord.class, RespiratoryRateRecord.class
                };
            }
            Instant now = Instant.now();
            range = new TimeInstantRangeFilter.Builder().setStartTime(now.minus(Duration.ofDays(7)))
                    .setEndTime(now).build();
        }

        void next() {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            if (index >= types.length) {
                Log.i("KnowMeProbe", logLine.toString().trim());
                done.accept(summary.toString().trim());
                return;
            }
            if (activity.checkSelfPermission(required[index]) != PackageManager.PERMISSION_GRANTED) {
                append("未授权");
                return;
            }
            try {
                read(types[index].asSubclass(Record.class));
            } catch (SecurityException denied) {
                append("未授权");
            } catch (HealthConnectException error) {
                failed(error);
            } catch (RuntimeException | LinkageError unavailable) {
                append("不支持");
            }
        }

        private <T extends Record> void read(Class<T> type) {
            final int current = index;
            ReadRecordsRequestUsingFilters<T> request = new ReadRecordsRequestUsingFilters.Builder<>(type)
                    .setTimeRangeFilter(range).setAscending(false).setPageSize(1).build();
            manager.readRecords(request, activity.getMainExecutor(),
                    new OutcomeReceiver<ReadRecordsResponse<T>, HealthConnectException>() {
                        @Override public void onResult(ReadRecordsResponse<T> result) {
                            if (activity.isFinishing() || activity.isDestroyed() || current != index) return;
                            String status = (result != null && !result.getRecords().isEmpty())
                                ? "有记录" : "无记录";
                            append(status);
                        }
                        @Override public void onError(HealthConnectException error) {
                            if (activity.isFinishing() || activity.isDestroyed() || current != index) return;
                            failed(error);
                        }
                    });
        }

        private void failed(HealthConnectException error) {
            int code = error == null ? HealthConnectException.ERROR_UNKNOWN : error.getErrorCode();
            if (code == HealthConnectException.ERROR_SECURITY) append("未授权");
            else if (code == HealthConnectException.ERROR_UNSUPPORTED_OPERATION) append("不支持");
            else if (code == HealthConnectException.ERROR_DATA_SYNC_IN_PROGRESS) append("同步中");
            else if (code == HealthConnectException.ERROR_RATE_LIMIT_EXCEEDED) append("限流");
            else append("错误码 " + code);
        }

        private void append(String status) {
            String name = names[index++];
            summary.append(name).append("  ").append(status).append('\n');
            logLine.append(name).append('=').append(status).append(' ');
            activity.getMainExecutor().execute(this::next);
        }
    }
}
