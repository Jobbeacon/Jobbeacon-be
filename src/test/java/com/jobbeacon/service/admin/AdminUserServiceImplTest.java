package com.jobbeacon.service.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.jobbeacon.constant.UserRole;
import com.jobbeacon.constant.UserStatus;
import com.jobbeacon.dto.request.admin.AdminUserUpdateRequest;
import com.jobbeacon.entity.User;
import com.jobbeacon.event.UserContactChangedEvent;
import com.jobbeacon.repository.CvProfileRepository;
import com.jobbeacon.repository.CvSkillMappingRepository;
import com.jobbeacon.repository.UserJobPreferenceRepository;
import com.jobbeacon.repository.UserRepository;
import com.jobbeacon.service.admin.impl.AdminUserServiceImpl;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

class AdminUserServiceImplTest {

  private final UserRepository userRepository = mock(UserRepository.class);
  private final CvProfileRepository cvProfileRepository = mock(CvProfileRepository.class);
  private final UserJobPreferenceRepository preferenceRepository = mock(UserJobPreferenceRepository.class);
  private final ApplicationEventPublisher eventPublisher = mock(ApplicationEventPublisher.class);
  private final AdminUserServiceImpl service = new AdminUserServiceImpl(
      userRepository, cvProfileRepository, mock(CvSkillMappingRepository.class), preferenceRepository, eventPublisher);

  private User user;

  @BeforeEach
  void setUp() {
    user = User.builder()
        .id(UUID.randomUUID())
        .firebaseUid("uid-1")
        .email("a@jobbeacon.vn")
        .displayName("A")
        .role(UserRole.USER)
        .status(UserStatus.ACTIVE)
        .build();
    when(userRepository.findById(user.getId())).thenReturn(Optional.of(user));
    when(userRepository.save(any(User.class))).thenAnswer(invocation -> invocation.getArgument(0));
    when(cvProfileRepository.findByUserId(user.getId())).thenReturn(Optional.empty());
    when(preferenceRepository.findByUserId(user.getId())).thenReturn(Optional.empty());
  }

  @Test
  void promotingToAdminPublishesTheNewRole() {
    AdminUserUpdateRequest request = new AdminUserUpdateRequest();
    request.setRole("admin");

    service.update(user.getId(), request);

    ArgumentCaptor<UserContactChangedEvent> captor = ArgumentCaptor.forClass(UserContactChangedEvent.class);
    verify(eventPublisher).publishEvent(captor.capture());
    assertThat(captor.getValue().user().userId()).isEqualTo(user.getId());
    assertThat(captor.getValue().user().role()).isEqualTo("ADMIN");
    assertThat(captor.getValue().user().status()).isEqualTo("ACTIVE");
  }

  @Test
  void lockingPublishesTheNewStatus() {
    AdminUserUpdateRequest request = new AdminUserUpdateRequest();
    request.setStatus("SUSPENDED");

    service.update(user.getId(), request);

    ArgumentCaptor<UserContactChangedEvent> captor = ArgumentCaptor.forClass(UserContactChangedEvent.class);
    verify(eventPublisher).publishEvent(captor.capture());
    assertThat(captor.getValue().user().status()).isEqualTo("SUSPENDED");
  }

  @Test
  void unchangedUserPublishesNothing() {
    AdminUserUpdateRequest request = new AdminUserUpdateRequest();
    request.setRole("USER");
    request.setStatus("ACTIVE");

    service.update(user.getId(), request);

    verify(eventPublisher, never()).publishEvent(any(Object.class));
  }
}
