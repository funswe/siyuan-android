/*
 * SiYuan - From thought to insight, with agents
 * Copyright (c) 2020-present, b3log.org
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.b3log.siyuan;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 远程内核连接逻辑（二开定制，新增文件，零冲突）。
 *
 * <p>完整流程：读取本机设置 → 无则弹登录框（地址+授权码）→ 校验 →
 * 保存设置 → 注入 cookie → 等待就绪 → 回调加载页面。</p>
 */
public final class RemoteKernel {

    /** verifyDetailed 的返回码 */
    public static final int VERIFY_OK = 0;
    public static final int VERIFY_AUTH_FAILED = 1;
    public static final int VERIFY_NETWORK_ERROR = 2;

    private RemoteKernel() {
    }

    /** 根据 verifyDetailed 结果生成对应的错误提示 */
    private static String failMessage(final int result, final String origin) {
        if (result == VERIFY_NETWORK_ERROR) {
            return "连接服务器失败，请检查网络或服务器地址（服务器：" + origin + "）";
        }
        return "授权码错误，请重新输入（服务器：" + origin + "）";
    }

    /**
     * 启动远程连接完整流程。在 MainActivity 的后台线程中调用。
     *
     * @param activity App 主 Activity（用于弹登录框 / 回主线程）
     * @param onReady  连接就绪后在主线程执行的回调（通常是 bootIndex）
     */
    public static void start(final Activity activity, final Runnable onReady) {
        final Handler main = new Handler(Looper.getMainLooper());
        final String savedCode = RemoteAuth.getAuthCode(activity);

        if (!savedCode.isEmpty()) {
            // 本机已有授权码：用当前保存的地址校验并连接（校验在 connect 内完成）
            connect(activity, main, RemoteSettings.origin(), savedCode, onReady, true);
            return;
        }

        // 无授权码：主线程弹登录框
        main.post(() -> RemoteAuth.showLoginDialog(activity, null, new RemoteAuth.Callback() {
            @Override
            public void onSubmit(final String origin, final String authCode, final Runnable dismiss) {
                new Thread(() -> {
                    // 只校验一次：这里校验成功后 cookie 已注入，直接 waitForServer，
                    // 不再走 connect() 里的重复校验（原来会 loginAuth 两次）。
                    final int result = verifyDetailed(origin, authCode);
                    if (result == VERIFY_OK) {
                        RemoteSettings.saveOrigin(origin);
                        RemoteAuth.saveAuthCode(activity, authCode);
                        main.post(() -> {
                            dismiss.run(); // 关闭登录框
                            Toast.makeText(activity, "登录成功", Toast.LENGTH_SHORT).show();
                        });
                        finishConnect(main, onReady);
                    } else {
                        main.post(() -> {
                            dismiss.run(); // 关闭旧框再弹新的，避免叠加
                            // 失败时保留刚输入的地址和授权码，用户不用重新输入
                            showLogin(activity, main, onReady, failMessage(result, origin), origin, authCode);
                        });
                    }
                }, "RemoteAuth").start();
            }

            @Override
            public void onCancel() {
                activity.finish();
            }
        }));
    }

    /** 弹出登录框（带错误提示） */
    private static void showLogin(final Activity activity, final Handler main, final Runnable onReady,
                                  final String message) {
        showLogin(activity, main, onReady, message, null, null);
    }

    /** 弹出登录框，带预填内容（登录失败重弹时保留用户刚才输入的地址与授权码） */
    private static void showLogin(final Activity activity, final Handler main, final Runnable onReady,
                                  final String message, final String prefillOrigin, final String prefillCode) {
        main.post(() -> RemoteAuth.showLoginDialog(activity, message, prefillOrigin, prefillCode, new RemoteAuth.Callback() {
            @Override
            public void onSubmit(final String origin, final String authCode, final Runnable dismiss) {
                new Thread(() -> {
                    final int result = verifyDetailed(origin, authCode);
                    if (result == VERIFY_OK) {
                        RemoteSettings.saveOrigin(origin);
                        RemoteAuth.saveAuthCode(activity, authCode);
                        main.post(dismiss); // 关闭登录框
                        finishConnect(main, onReady); // 已鉴权，不再重复校验
                    } else {
                        main.post(() -> {
                            dismiss.run(); // 关闭旧框再弹新的
                            showLogin(activity, main, onReady, failMessage(result, origin), origin, authCode);
                        });
                    }
                }, "RemoteAuth").start();
            }

            @Override
            public void onCancel() {
                activity.finish();
            }
        }));
    }

    /**
     * 用给定地址和授权码连接：校验 cookie → 等待就绪 → 回调。
     *
     * @param reAuthOnFail 校验失败时是否清除授权码并要求重新登录
     */
    private static void connect(final Activity activity, final Handler main, final String origin,
                                final String authCode, final Runnable onReady, final boolean reAuthOnFail) {
        new Thread(() -> {
            final int result = verifyDetailed(origin, authCode);
            if (result != VERIFY_OK) {
                Log.w("remote", "verify failed with saved info, result=" + result + ", origin=" + origin);
                if (reAuthOnFail) {
                    if (result == VERIFY_AUTH_FAILED) {
                        // 授权码确实失效：清除已保存的授权码后要求重新登录
                        RemoteAuth.clearAuthCode(activity);
                    }
                    // 网络/服务器异常（如 502）时不清除已保存的授权码，只提示重试并保留输入
                    showLogin(activity, main, onReady, failMessage(result, origin), origin, authCode);
                }
                return;
            }
            finishConnect(main, onReady);
        }, "RemoteBoot").start();
    }

    /** 已完成鉴权，只等待服务就绪并回调（登录流程用，避免重复 loginAuth） */
    private static void finishConnect(final Handler main, final Runnable onReady) {
        new Thread(() -> {
            waitForServer(RemoteSettings.origin());
            main.post(onReady); // onReady 内部会刷新地址字段并加载页面
        }, "RemoteBoot").start();
    }

    /**
     * 向指定服务器校验授权码，成功则把 siyuan cookie 注入 WebView CookieManager。
     */
    public static boolean verify(final String origin, final String authCode) {
        return verifyDetailed(origin, authCode) == VERIFY_OK;
    }

    /**
     * 同 verify，但返回具体结果：VERIFY_OK / VERIFY_AUTH_FAILED / VERIFY_NETWORK_ERROR。
     * 区分“授权码错误”和“网络/服务器异常”（如反向代理 502），避免把 502 误报成授权码错误。
     */
    public static int verifyDetailed(final String origin, final String authCode) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(origin + "/api/system/loginAuth").openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("Content-Type", "application/json");
            final String safe = authCode.replace("\\", "\\\\").replace("\"", "\\\"");
            final String body = "{\"authCode\":\"" + safe + "\"}";
            final OutputStream os = conn.getOutputStream();
            os.write(body.getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.close();

            final int code = conn.getResponseCode();
            final String setCookie = conn.getHeaderField("Set-Cookie");
            Log.i("remote-auth", "origin=" + origin + " login code=" + code
                    + " cookie=" + (null == setCookie ? "null" : setCookie.split(";")[0]));
            if (code == 200) {
                if (null != setCookie && !setCookie.isEmpty()) {
                    final String cookie = setCookie.split(";")[0]; // siyuan=xxxxx
                    final android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
                    cm.setCookie(origin, cookie);
                    cm.flush();
                    Log.i("remote-auth", "auth cookie injected for " + origin);
                    return VERIFY_OK;
                }
                // 服务器 200 但没发 cookie：授权码不对
                return VERIFY_AUTH_FAILED;
            }
            if (code >= 400 && code < 500) {
                // 4xx：授权码/地址问题
                return VERIFY_AUTH_FAILED;
            }
            // 5xx 等：服务器或网络异常（例如反向代理 502）
            return VERIFY_NETWORK_ERROR;
        } catch (final Exception e) {
            Utils.logError("remote-auth", "authenticate failed for " + origin, e);
            return VERIFY_NETWORK_ERROR;
        } finally {
            if (null != conn) {
                conn.disconnect();
            }
        }
    }

    /** 保留旧签名（兼容可能的其它调用），用当前保存的地址 */
    public static boolean verify(final String authCode) {
        return verify(RemoteSettings.origin(), authCode);
    }

    /** 等待指定服务器的内核 HTTP 服务就绪 */
    public static void waitForServer(final String origin) {
        HttpURLConnection conn = null;
        for (int i = 0; i < 300; i++) { // 最多约 30 秒
            try {
                conn = (HttpURLConnection) new URL(origin + "/api/system/bootProgress").openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(3000);
                final int code = conn.getResponseCode();
                if (code == 200) {
                    Log.i("remote", "remote server is ready: " + origin);
                    conn.disconnect();
                    return;
                }
            } catch (final Exception ignored) {
                // 服务器还没就绪，继续重试
            } finally {
                if (null != conn) {
                    conn.disconnect();
                    conn = null;
                }
            }
            try {
                Thread.sleep(100);
            } catch (final InterruptedException ignored) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        Log.i("remote", "remote server not ready after timeout, continue anyway");
    }

    /** 保留旧签名（兼容） */
    public static void waitForServer() {
        waitForServer(RemoteSettings.origin());
    }
}
