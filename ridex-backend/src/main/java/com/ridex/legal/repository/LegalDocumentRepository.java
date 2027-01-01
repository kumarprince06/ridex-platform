package com.ridex.legal.repository;

import java.util.List;

import com.ridex.legal.entity.LegalDocument;
import org.springframework.data.jpa.repository.JpaRepository;

public interface LegalDocumentRepository extends JpaRepository<LegalDocument, String> {

    List<LegalDocument> findAllByOrderBySlugAsc();
}
