package com.kashi.grc.vendor.library.repository;

import com.kashi.grc.vendor.library.domain.VendorLibraryEntry;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface VendorLibraryEntryRepository extends JpaRepository<VendorLibraryEntry, Long>, VendorLibraryEntryRepositoryCustom {

    Optional<VendorLibraryEntry> findByIdAndIsDeletedFalse(Long id);

    Optional<VendorLibraryEntry> findByDomainAndIsDeletedFalse(String domain);
}
