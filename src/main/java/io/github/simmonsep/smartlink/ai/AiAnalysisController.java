package io.github.simmonsep.smartlink.ai;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ai")
public class AiAnalysisController {

    private final AnalysisService analysisService;

    public AiAnalysisController(AnalysisService analysisService) {
        this.analysisService = analysisService;
    }

    @PostMapping("/analysis")
    public ResponseEntity<AnalysisReport> analyse(@RequestBody AnalysisRequest request,
                                                 Authentication authentication) {
        return ResponseEntity.ok(analysisService.analyse(
            request.shortKey(), callerId(authentication), request.from(), request.to(), request.question()));
    }

    private Long callerId(Authentication authentication) {
        if (authentication != null && authentication.getPrincipal() instanceof Long userId) {
            return userId;
        }
        return null;
    }
}
