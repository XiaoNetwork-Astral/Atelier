package me.bluefunny.atelier.subscription;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;

/** Only fixed, localized status messages cross the browser boundary. */
final class SignInPage {
    private SignInPage() {
    }

    enum Result {
        VERIFYING("正在验证登录", "正在核对账户和订阅权限", "Verifying sign-in",
                "Checking your account and plan access"),

        APPROVED("登录成功", "已获得订阅权限，关闭此页后回到游戏选择模型", "Signed in",
                "Close this tab and return to the game to choose a model for your plan"),

        LIMITED("已登录，尚未获得订阅权限", "请回到游戏中重新授权，或选择其他连接方式", "Signed in without plan access",
                "Return to the game to grant plan access or choose another connection"),

        CANCELLED("登录已取消", "可以关闭此页，回到游戏中重新登录", "Sign-in cancelled",
                "Close this tab and return to the game to try again"),

        FAILED_AUTHORIZATION("授权请求失败", "请回到游戏中查看错误详情，再重新登录", "Authorization request failed",
                "Return to the game for details and try signing in again"),

        FAILED_IDENTITY("账户身份验证失败", "请回到游戏中查看验证错误，再重新登录", "Account verification failed",
                "Check the verification error in the game and sign in again"),

        FAILED_ACCOUNT("登录账户与登记账户不符", "请回到游戏中重试，并在浏览器中使用原账户登录",
                "Sign-in account does not match the registered account",
                "Retry from the game and sign in with the original account in your browser"),

        FAILED_EXPIRED("登录授权已失效", "请关闭此页，回到游戏中重新登录", "Sign-in authorization expired",
                "Close this tab and start a new sign-in from the game"),

        FAILED_STORAGE("无法读取或保存本机登录注册信息", "请检查用户主目录中本机登录注册信息的读写权限，再重新登录",
                "Could not read or save local sign-in registration",
                "Check read and write permissions for the registration in your home folder, then sign in again"),

        FAILED_CLIENT("客户端注册信息未获接受", "请回到游戏中重新授权，或选择其他连接方式", "Client registration rejected",
                "Return to the game to authorize again or choose another connection"),

        INVALID("登录链接无效或已过期", "请关闭此页，从游戏中重新发起登录", "Invalid or expired callback",
                "Close this tab and start a new sign-in from the game"),

        LOST("未能获取登录结果", "请回到游戏中查看登录状态", "Could not retrieve the result",
                "Return to the game to check your sign-in status");

        static Result failure(SignIn.Reason reason) {
            return switch (reason) {
                case CANCELLED, DECLINED, CLOSED -> CANCELLED;
                case INVALID_CALLBACK -> INVALID;
                case TIMEOUT, INVALID_GRANT -> FAILED_EXPIRED;
                case INVALID_CLIENT -> FAILED_CLIENT;
                case INVALID_IDENTITY -> FAILED_IDENTITY;
                case ACCOUNT_MISMATCH -> FAILED_ACCOUNT;
                case LOCAL_STORAGE -> FAILED_STORAGE;
                default -> FAILED_AUTHORIZATION;
            };
        }

        private final String zhTitle;
        private final String zhMessage;
        private final String enTitle;
        private final String enMessage;

        Result(String zhTitle, String zhMessage, String enTitle, String enMessage) {
            this.zhTitle = zhTitle;
            this.zhMessage = zhMessage;
            this.enTitle = enTitle;
            this.enMessage = enMessage;
        }

        String title(boolean zh) {
            return zh ? zhTitle : enTitle;
        }

        String message(boolean zh) {
            return zh ? zhMessage : enMessage;
        }
    }

    static void status(HttpExchange exchange, Result result, boolean zh) throws IOException {
        var body = new JsonObject();
        body.addProperty("result", result.name().startsWith("FAILED_") ? "FAILED" : result.name());
        body.addProperty("title", result.title(zh));
        body.addProperty("message", result.message(zh));
        send(exchange, 200, "application/json", body.toString());
    }

    static void page(HttpExchange exchange, boolean valid, boolean zh, String path, String nonce) throws IOException {
        exchange.getResponseHeaders().set("Content-Security-Policy",
                "default-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'; connect-src 'self'; "
                        + "script-src 'nonce-" + nonce + "'; style-src 'nonce-" + nonce + "'");
        Result result = valid ? Result.VERIFYING : Result.INVALID;
        String html = """
                <!doctype html>
                <html lang="@lang"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
                <title>@title | Atelier</title>
                <script nonce="@nonce">history.replaceState(null, "", location.pathname)</script>
                <style nonce="@nonce">
                *{box-sizing:border-box}
                body{margin:0;min-height:100vh;display:grid;place-items:center;padding:16px;
                  background:#08131d;color:#eaf3fa;font:16px/1.625 system-ui,sans-serif}
                main{--accent:#7cdde8;--tone:#175767;background:#0e1b28;width:min(100%,448px);
                  padding:6px;overflow-wrap:anywhere}
                main,section,i{clip-path:polygon(12px 0,calc(100% - 12px) 0,calc(100% - 12px) 3px,
                  calc(100% - 6px) 3px,calc(100% - 6px) 6px,calc(100% - 3px) 6px,calc(100% - 3px) 12px,
                  100% 12px,100% calc(100% - 12px),calc(100% - 3px) calc(100% - 12px),
                  calc(100% - 3px) calc(100% - 6px),calc(100% - 6px) calc(100% - 6px),
                  calc(100% - 6px) calc(100% - 3px),calc(100% - 12px) calc(100% - 3px),
                  calc(100% - 12px) 100%,12px 100%,12px calc(100% - 3px),6px calc(100% - 3px),
                  6px calc(100% - 6px),3px calc(100% - 6px),3px calc(100% - 12px),0 calc(100% - 12px),
                  0 12px,3px 12px,3px 6px,6px 6px,6px 3px,12px 3px)}
                header{display:flex;align-items:center;gap:10px;padding:10px 18px 16px;font-size:14px;color:#aec4d2}
                b{color:#eaf3fa;font-size:17px;letter-spacing:.04em;margin-right:auto}
                header:before{content:"";width:16px;height:16px;border:3px solid #7cdde8;
                  background:linear-gradient(#7cdde8,#7cdde8) bottom right/8px 8px no-repeat}
                section{background:#182c3b;padding:clamp(20px,6vw,32px)}
                i{display:grid;place-items:center;background:var(--tone);width:48px;height:48px}
                i:before{content:"";width:24px;height:24px;background:var(--accent);
                  clip-path:path("M10 2h4v12h-4z M10 18h4v4h-4z")}
                h1{margin:20px 0 8px;font-size:clamp(21px,5vw,24px);line-height:1.35;color:var(--accent);text-wrap:balance}
                p{margin:0;color:#c5d8e4;text-wrap:balance}
                [data-result=VERIFYING] i:before{clip-path:path("M4 2h16v4h-2v4h-4v4h4v4h2v4H4v-4h2v-4h4v-4H6V6H4z")}
                [data-result=APPROVED]{--accent:#78e7b0;--tone:#17483e}
                [data-result=APPROVED] i:before{clip-path:path("M0 12h4v2h2v2h2v-2h2v-2h2v-2h2V8h2V6h2V4h4v4h-2v2h-2v2h-2v2h-2v2h-2v2h-2v2H6v-2H4v-2H2v-2H0z")}
                [data-result=FAILED],[data-result=INVALID]{--accent:#ff9097;--tone:#502731}
                :is([data-result=FAILED],[data-result=INVALID]) i:before{
                  clip-path:path("M2 4h2V2h2v2h2v2h2v2h4V6h2V4h2V2h2v2h2v2h-2v2h-2v2h-2v4h2v2h2v2h2v2h-2v2h-2v-2h-2v-2h-2v-2h-4v2H8v2H6v2H4v-2H2v-2h2v-2h2v-2h2v-4H6V8H4V6H2z")}
                [data-result=LIMITED],[data-result=LOST],[data-result=CANCELLED]{--accent:#ffcf82;--tone:#463925}
                @media(prefers-reduced-motion:no-preference){
                  [data-result=VERIFYING] i:before{animation:wait 1.2s ease-in-out infinite}
                  @keyframes wait{50%{transform:rotate(180deg)}100%{transform:rotate(360deg)}}}
                </style></head><body><main data-result="@result">
                <header><b>Atelier</b> ChatGPT</header>
                <section aria-live="polite" aria-atomic="true">
                <i aria-hidden="true"></i><h1>@title</h1><p>@message</p></section></main>
                <script nonce="@nonce">
                const panel = document.querySelector('main');
                function show({result,title,message}){
                  panel.dataset.result=result;
                  document.title=title+' | Atelier';
                  panel.querySelector('h1').textContent=title;
                  panel.querySelector('p').textContent=message;
                }
                let misses=0;
                async function check(){
                  try {
                    const reply=await fetch('@path',{cache:'no-store',credentials:'omit',redirect:'error'});
                    if(!reply.ok) throw Error();
                    const status=await reply.json();
                    if(status.result!=='VERIFYING') return show(status);
                    misses=0;
                  } catch {
                    if(++misses>=4) return show({result:'LOST',title:'@lostTitle',message:'@lostMessage'});
                  }
                  setTimeout(check,450);
                }
                if(panel.dataset.result==='VERIFYING') check();
                </script></body></html>
                """
                .replace("@lang", zh ? "zh-CN" : "en").replace("@title", result.title(zh))
                .replace("@message", result.message(zh))
                .replace("@nonce", nonce).replace("@path", valid ? path : "").replace("@result", result.name())
                .replace("@lostTitle", Result.LOST.title(zh)).replace("@lostMessage", Result.LOST.message(zh));
        send(exchange, valid ? 200 : 400, "text/html", html);
    }

    private static void send(HttpExchange exchange, int status, String type, String value) throws IOException {
        var headers = exchange.getResponseHeaders();
        headers.set("Cache-Control", "no-store");
        headers.set("Content-Type", type + "; charset=utf-8");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Cross-Origin-Resource-Policy", "same-origin");
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
