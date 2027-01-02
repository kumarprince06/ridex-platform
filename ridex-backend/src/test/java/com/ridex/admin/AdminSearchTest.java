package com.ridex.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import com.ridex.IntegrationTest;

import com.ridex.auth.repository.UserRepository;
import com.ridex.auth.entity.User;
import com.ridex.auth.enums.UserRole;
import com.ridex.auth.enums.UserStatus;
import com.ridex.rider.service.RiderProfileService;
import com.ridex.shuttle.service.AdminShuttleService;
import com.ridex.shuttle.dto.RouteRequest;
import com.ridex.admin.service.AdminSearch;

@IntegrationTest
class AdminSearchTest {

    @Autowired private AdminSearch search;
    @Autowired private UserRepository userRepository;
    @Autowired private RiderProfileService riderProfileService;
    @Autowired private AdminShuttleService admin;

    @Test
    void findsARiderByEmailAndARouteByCode() {
        String email = "findme-" + System.nanoTime() + "@example.com";
        User user = new User();
        user.setEmail(email);
        user.setPasswordHash("irrelevant");
        user.setStatus(UserStatus.ACTIVE);
        user.setRoles(EnumSet.of(UserRole.RIDER));
        userRepository.save(user);
        riderProfileService.createFor(user);
        String code = "FIND" + System.nanoTime() % 100_000;
        admin.create(new RouteRequest(code, "Search test route", null, false));

        assertThat(search.search(email)).anyMatch(hit -> "RIDER".equals(hit.kind()) && email.equals(hit.detail()));
        assertThat(search.search(code)).anyMatch(hit -> "ROUTE".equals(hit.kind()) && code.equals(hit.detail()));
        assertThat(search.search("x")).isEmpty();
    }
}
