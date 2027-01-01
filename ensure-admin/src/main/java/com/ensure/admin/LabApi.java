package com.ensure.admin;

import com.ensure.proxy.config.*;
import com.ensure.proxy.config.LabChannel.*;
import com.fasterxml.jackson.databind.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import static com.ensure.admin.Api.*;

/** 管理端只校验会话、已生效版本并请求固定回环通道，绝不加载模型。 */
@RestController
class LabApi {
    private final Catalog catalog;
    private final ObjectMapper json;
    private final LabChannel channel = LabChannel.configured();
    private final Semaphore slot = new Semaphore(1);

    LabApi(Catalog catalog, ObjectMapper json) { this.catalog = catalog; this.json = json; }

    @PostMapping(value="/api/admin/lab/analyze", consumes="application/json")
    Envelope analyze(HttpServletRequest req) throws IOException {
        require(channel != null,503,"LAB_DISABLED");
        require(slot.tryAcquire(),429,"LAB_BUSY");
        long start = now();
        try {
            byte[] bytes = req.getInputStream().readNBytes(LabChannel.LIMIT+1);
            require(bytes.length<=LabChannel.LIMIT,413,"TOO_LARGE");
            Input input;
            try {
                var tree = json.readTree(bytes);
                require(tree != null && tree.path("text").isTextual() && tree.path("version").isIntegralNumber()
                        && tree.path("site").isTextual() && tree.path("route").isTextual() && tree.path("path").isTextual()
                        && tree.path("mode").isTextual() && tree.path("first").isTextual()
                        && tree.path("second").isTextual(),400,"INVALID_INPUT");
                input = json.treeToValue(tree, Input.class);
            } catch (IOException invalid) { throw new Problem(400,"INVALID_INPUT"); }
            require(input.valid(),400,"INVALID_INPUT");
            var site = catalog.source(input.site());
            req.setAttribute("site",site.id());
            require(site.enabled() && site.config().ai().enabled(),503,"AI_OFF");
            var head = catalog.status(input.site(),HotConfig.MASKING_POLICIES);
            var receipt = (HotConfig.Receipt)head.get("receipt");
            require(receipt != null,503,"PROXY_OFFLINE");
            require(Boolean.TRUE.equals(head.get("matchesDisk")) && "APPLIED".equals(receipt.result()) && receipt.loadedVersion()==input.version()
                    && receipt.loadedSha256().equals(head.get("sha256"))
                    && Objects.equals(head.get("confirmed_version"),input.version()),409,"STALE");
            long sent=System.nanoTime();
            JsonNode answer;
            try {
                answer = exchange(new Request(input,receipt.loadedSha256(),now(),id(),receipt.instanceId()));
            } catch(Problem failure) {
                throw diagnostic(req,failure.status,failure.getMessage(),start,(System.nanoTime()-sent)/1_000_000,null);
            }
            long wait=(System.nanoTime()-sent)/1_000_000;
            if (answer.has("error")) {
                String code = answer.path("error").asText();
                throw diagnostic(req,switch(code) {
                    case "STALE" -> 409;
                    case "PROXY_TIMEOUT","TIMEOUT" -> 504;
                    case "FIELD","TOO_LONG","LIMIT_EXCEEDED","INVALID_INPUT","INCOMPLETE" -> 422;
                    default -> 503;
                },code,start,wait,answer);
            }
            require(answer.path("site").asText().equals(input.site()) && answer.path("version").asLong()==input.version(),
                    409,"STALE");
            req.setAttribute("summary","ms="+(now()-start)+",wait="+wait+",queue="+answer.path("queueMs").asLong()
                    +",proxy="+answer.path("proxyMs").asLong()+",model="+answer.path("modelMs").asLong()
                    +",count="+(answer.path("rules").size()+answer.path("predictions").size()));
            ((com.fasterxml.jackson.databind.node.ObjectNode)answer)
                    .put("experimentId",Objects.toString(req.getAttribute("rid")))
                    .put("adminMs",now()-start).put("waitMs",wait)
                    .put("overheadMs",Math.max(0,wait-answer.path("proxyMs").asLong()-answer.path("queueMs").asLong()));
            return ok(req,answer);
        } finally { slot.release(); }
    }

    private Problem diagnostic(HttpServletRequest req,int status,String code,long start,long wait,JsonNode answer) {
        var data=json.createObjectNode().put("adminMs",now()-start).put("waitMs",wait);
        if(answer!=null && answer.has("queueMs"))
            data.put("queueMs",answer.path("queueMs").asLong()).put("observedMs",answer.path("observedMs").asLong());
        req.setAttribute("summary",code+",ms="+(now()-start)+",wait="+wait+
                ",queue="+data.path("queueMs").asLong(-1)+",observed="+data.path("observedMs").asLong(-1));
        req.setAttribute("labDiagnostic",data);
        return new Problem(status,code);
    }

    private JsonNode exchange(Request data) {
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofMillis(500)).build()) {
            byte[] request = json.writeValueAsBytes(data);
            String signature = channel.sign("request",request);
            var call = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+LabChannel.PORT+LabChannel.PATH))
                    .timeout(Duration.ofMillis(2800)).header("X-Lab",signature)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(request)).build();
            var res = client.send(call,HttpResponse.BodyHandlers.ofByteArray());
            require(res.statusCode()!=429,429,"LAB_BUSY");
            require(res.statusCode()!=504,504,"PROXY_TIMEOUT");
            require(res.statusCode()==200 && res.body().length<=262144 &&
                    channel.verify(res.headers().firstValue("X-Lab").orElse(null),signature,res.body()),503,"LAB_OFFLINE");
            return json.readTree(res.body());
        } catch (HttpConnectTimeoutException timeout) { throw new Problem(504,"CONNECT_TIMEOUT"); }
        catch (HttpTimeoutException timeout) { throw new Problem(504,"ADMIN_TIMEOUT"); }
        catch (InterruptedException cancelled) { Thread.currentThread().interrupt(); throw new Problem(503,"LAB_OFFLINE"); }
        catch (IOException failure) { throw new Problem(503,"LAB_OFFLINE"); }
    }
}
