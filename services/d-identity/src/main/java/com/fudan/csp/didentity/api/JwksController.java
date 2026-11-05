package com.fudan.csp.didentity.api;

import com.fudan.csp.didentity.config.IdentityJwtConfig.IdentitySigningKey;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-D-002：GET /.well-known/jwks.json —— 公开端点，只返回公钥。
 *
 * <p>各服务启动时拉取并缓存 10 分钟，之后本地验签，不逐次调用身份服务
 * （避免公共层成为每次请求的瓶颈）。</p>
 */
@RestController
@RequestMapping("/api/d/identity/v1")
public class JwksController {

    private final IdentitySigningKey signingKey;

    public JwksController(IdentitySigningKey signingKey) {
        this.signingKey = signingKey;
    }

    @GetMapping("/.well-known/jwks.json")
    public Map<String, Object> jwks() {
        // toJSONObject() 只含 kty/kid/use/alg/n/e，与契约 RsaPublicJwk 的字段集合一致
        return Map.of("keys", List.of(signingKey.publicJwk().toJSONObject()));
    }
}
