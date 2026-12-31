package me.bluefunny.atelier.test.mixin;

import java.io.InputStream;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import me.bluefunny.atelier.protocol.ChatApi;
import me.bluefunny.atelier.test.CreativeEvidence;

@Mixin(value = ChatApi.class, remap = false)
abstract class TestApiMixin {
    @ModifyArg(method = "request", index = 0, at = @At(value = "INVOKE", remap = false, target = "Ljava/net/http/HttpRequest$BodyPublishers;ofString(Ljava/lang/String;Ljava/nio/charset/Charset;)Ljava/net/http/HttpRequest$BodyPublisher;"))
    private String atelier$observeRequest(String body) {
        return CreativeEvidence.request((ChatApi) (Object) this, body);
    }

    @Inject(method = "complete", at = @At("RETURN"))
    private void atelier$observeCompletion(JsonArray messages,
            CallbackInfoReturnable<CompletableFuture<JsonObject>> callback) {
        CreativeEvidence.observeCompletion((ChatApi) (Object) this, callback.getReturnValue());
    }

    @ModifyVariable(method = "read", at = @At("HEAD"), argsOnly = true, ordinal = 0)
    private HttpResponse<InputStream> atelier$observeStatus(HttpResponse<InputStream> response) {
        CreativeEvidence.responseStatus((ChatApi) (Object) this, response.statusCode());
        return response;
    }

    @ModifyVariable(method = "read", at = @At("STORE"), ordinal = 0)
    private JsonObject atelier$observeUsage(JsonObject body) {
        CreativeEvidence.responseUsage((ChatApi) (Object) this, body);
        return body;
    }

    @Inject(method = "read", at = @At("RETURN"))
    private void atelier$observeResponse(CallbackInfoReturnable<JsonObject> callback) {
        CreativeEvidence.reply((ChatApi) (Object) this, callback.getReturnValue());
    }
}
