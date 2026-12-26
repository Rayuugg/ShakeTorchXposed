package com.custom.shaketorch;

import android.app.Application;
import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {

    // 摇晃力度阈值（单位 m/s²，去除重力后净加速度，22f 适合用力甩动两下，防走路误触）
    private static final float SHAKE_THRESHOLD = 22.0f;
    // 两次有效甩动之间的最小间隔（毫秒）
    private static final int MIN_SHAKE_INTERVAL_MS = 120;
    // 完成一次双甩动作的最大时间窗口（毫秒）
    private static final int SHAKE_WINDOW_MS = 700;
    // 触发后的冷却时间（毫秒），防止连续误开关
    private static final int COOLDOWN_MS = 1200;

    private boolean isInitialized = false;
    private boolean isTorchOn = false;
    private int shakeCount = 0;
    private long lastShakeTime = 0;
    private long lastTriggerTime = 0;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"com.android.systemui".equals(lpparam.packageName)) {
            return;
        }

        XposedHelpers.findAndHookMethod(
                Application.class,
                "onCreate",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (isInitialized) return;
                        isInitialized = true;
                        Context context = (Context) param.thisObject;
                        initShakeListener(context);
                    }
                }
        );
    }

    private void initShakeListener(Context context) {
        try {
            SensorManager sensorManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
            CameraManager cameraManager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            PowerManager powerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);

            if (sensorManager == null || cameraManager == null) return;

            String torchCameraId = findFlashCameraId(cameraManager);
            if (torchCameraId == null) return;

            // 同步系统手电筒真实状态（防止通过下拉控制中心关闭后状态不同步）
            cameraManager.registerTorchCallback(new CameraManager.TorchCallback() {
                @Override
                public void onTorchModeChanged(String cameraId, boolean enabled) {
                    if (cameraId.equals(torchCameraId)) {
                        isTorchOn = enabled;
                    }
                }
            }, null);

            Sensor accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION);
            if (accelerometer == null) {
                accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            }

            final boolean isLinear = (accelerometer != null && accelerometer.getType() == Sensor.TYPE_LINEAR_ACCELERATION);

            SensorEventListener listener = new SensorEventListener() {
                @Override
                public void onSensorChanged(SensorEvent event) {
                    long now = System.currentTimeMillis();
                    if (now - lastTriggerTime < COOLDOWN_MS) return;

                    // 可选防误触：若仅希望在息屏或锁屏时触发，取消下面两行注释
                    // if (powerManager != null && powerManager.isInteractive()) return;

                    float x = event.values[0];
                    float y = event.values[1];
                    float z = event.values[2];

                    double acceleration = Math.sqrt(x * x + y * y + z * z);
                    if (!isLinear) {
                        acceleration = Math.abs(acceleration - SensorManager.GRAVITY_EARTH);
                    }

                    if (acceleration > SHAKE_THRESHOLD) {
                        if (now - lastShakeTime > SHAKE_WINDOW_MS) {
                            shakeCount = 0;
                        }
                        if (now - lastShakeTime > MIN_SHAKE_INTERVAL_MS) {
                            shakeCount++;
                            lastShakeTime = now;

                            if (shakeCount >= 2) {
                                shakeCount = 0;
                                lastTriggerTime = now;
                                toggleTorch(context, cameraManager, torchCameraId);
                            }
                        }
                    }
                }

                @Override
                public void onAccuracyChanged(Sensor sensor, int accuracy) {}
            };

            sensorManager.registerListener(listener, accelerometer, SensorManager.SENSOR_DELAY_GAME);
            XposedBridge.log("ShakeTorch: Sensor listener registered in SystemUI.");

        } catch (Throwable t) {
            XposedBridge.log("ShakeTorch Error: " + t.getMessage());
        }
    }

    private String findFlashCameraId(CameraManager cameraManager) throws Exception {
        for (String id : cameraManager.getCameraIdList()) {
            CameraCharacteristics chars = cameraManager.getCameraCharacteristics(id);
            Boolean hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            Integer lensFacing = chars.get(CameraCharacteristics.LENS_FACING);
            if (Boolean.TRUE.equals(hasFlash) && lensFacing != null
                    && lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
                return id;
            }
        }
        return null;
    }

    private void toggleTorch(Context context, CameraManager cameraManager, String cameraId) {
        try {
            boolean targetState = !isTorchOn;
            cameraManager.setTorchMode(cameraId, targetState);
            vibrateFeedback(context);
        } catch (Throwable t) {
            XposedBridge.log("ShakeTorch Toggle Error: " + t.getMessage());
        }
    }

    private void vibrateFeedback(Context context) {
        try {
            Vibrator vibrator;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager vm = (VibratorManager) context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                vibrator = vm != null ? vm.getDefaultVibrator() : null;
            } else {
                vibrator = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (vibrator != null && vibrator.hasVibrator()) {
                vibrator.vibrate(VibrationEffect.createOneShot(45, VibrationEffect.DEFAULT_AMPLITUDE));
            }
        } catch (Throwable ignored) {}
    }
}
