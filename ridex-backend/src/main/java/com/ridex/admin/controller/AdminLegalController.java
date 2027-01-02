package com.ridex.admin.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import com.ridex.legal.service.LegalDocumentService;
import com.ridex.legal.dto.LegalDocumentResponse;
import com.ridex.legal.dto.UpdateLegalDocumentRequest;
import com.ridex.platform.security.JwtPrincipal;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import com.ridex.admin.service.Audited;

/** Terms and privacy text. Audited: "what did the terms say when this rider signed up" matters. */
@Tag(name = "Admin: legal")
@RestController
@RequestMapping("/api/v1/admin/legal")
@RequiredArgsConstructor
@PreAuthorize("hasAnyRole('OPS_ADMIN', 'SUPER_ADMIN')")
public class AdminLegalController {

    private final LegalDocumentService legalDocumentService;

    /** Every document with its current text, for the console editor. */
    @Operation(summary = "List every legal document with its current text")
    @GetMapping
    @ResponseStatus(HttpStatus.OK)
    public List<LegalDocumentResponse> all() {
        return legalDocumentService.all();
    }

    /** Replaces a document's title and text; live on the next open in the apps. */
    @Audited(action = "LEGAL_DOCUMENT_CHANGED", targetType = "LEGAL_DOCUMENT")
    @Operation(summary = "Replace a legal document's title and text")
    @PutMapping("/{slug}")
    @ResponseStatus(HttpStatus.OK)
    public LegalDocumentResponse update(@AuthenticationPrincipal JwtPrincipal principal,
            @PathVariable String slug, @Valid @RequestBody UpdateLegalDocumentRequest request) {
        return legalDocumentService.update(slug, request, principal.userId());
    }
}
