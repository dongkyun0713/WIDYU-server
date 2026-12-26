package com.widyu.fcm.dto.response;

import com.widyu.fcm.FcmNotification;
import com.widyu.fcm.NotificationIcon;
import com.widyu.global.infrastructure.s3.StoredFileUrl;
import com.widyu.notification.NotificationCenterFilter;
import java.time.LocalDateTime;

/** category는 탭 값(/fcm/categories의 label), icon은 앱 내장 아이콘 종류다(LLD-0195). */
public record FcmNotificationResponse(
        Long notificationId,
        @StoredFileUrl String image,
        String category,
        String icon,
        String title,
        String content,
        LocalDateTime createdAt,
        boolean isRead,
        String path
) {
    public static FcmNotificationResponse from(FcmNotification n) {
        String path = "";
        if (n.getDeepLink() != null) {
            path = n.getDeepLink();
        }
        return new FcmNotificationResponse(
                n.getId(),
                n.getImage(),
                NotificationCenterFilter.categoryOf(n),
                NotificationIcon.of(n).name(),
                n.getTitle(),
                n.getBody(),
                n.getCreatedAt(),
                n.isRead(),
                path
        );
    }
}
