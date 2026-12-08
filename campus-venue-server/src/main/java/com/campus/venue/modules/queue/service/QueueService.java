package com.campus.venue.modules.queue.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.campus.venue.common.constant.ConfigKeys;
import com.campus.venue.common.constant.NoticeTypes;
import com.campus.venue.common.constant.Status;
import com.campus.venue.common.exception.BizException;
import com.campus.venue.common.result.PageResult;
import com.campus.venue.common.result.ResultCode;
import com.campus.venue.modules.notice.service.NoticeService;
import com.campus.venue.modules.queue.entity.WaitingQueue;
import com.campus.venue.modules.queue.mapper.WaitingQueueMapper;
import com.campus.venue.modules.reservation.entity.Reservation;
import com.campus.venue.modules.reservation.mapper.ReservationMapper;
import com.campus.venue.modules.reservation.service.ReservationService;
import com.campus.venue.modules.reservation.service.SlotService;
import com.campus.venue.modules.user.entity.SysUser;
import com.campus.venue.modules.user.mapper.SysUserMapper;
import com.campus.venue.modules.user.service.SysConfigService;
import com.campus.venue.modules.venue.entity.VenueCourt;
import com.campus.venue.modules.venue.mapper.VenueCourtMapper;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 候补队列服务：满场加入候补 -> 有人释放槽位 -> 通知队首 -> 10 分钟内确认 -> 生成预约。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QueueService {

    private final WaitingQueueMapper queueMapper;
    private final VenueCourtMapper venueCourtMapper;
    private final SysUserMapper sysUserMapper;
    private final ReservationMapper reservationMapper;
    private final ReservationService reservationService;
    private final NoticeService noticeService;
    private final SysConfigService configService;

    public record JoinDTO(@NotNull(message = "场地不能为空") Long courtId,
                          @NotNull(message = "日期不能为空") LocalDate resvDate,
                          @NotNull(message = "开始时段不能为空") Integer startSlot,
                          @NotNull(message = "结束时段不能为空") Integer endSlot) {
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> join(Long userId, JoinDTO dto) {
        long exists = queueMapper.selectCount(Wrappers.<WaitingQueue>lambdaQuery()
                .eq(WaitingQueue::getUserId, userId)
                .eq(WaitingQueue::getCourtId, dto.courtId())
                .eq(WaitingQueue::getResvDate, dto.resvDate())
                .in(WaitingQueue::getStatus, Status.QUEUE_WAITING, Status.QUEUE_NOTIFIED));
        if (exists > 0) {
            throw new BizException(ResultCode.WINDOWS_ERROR, "您已在候补队列中，请等待递补通知");
        }
        WaitingQueue queue = new WaitingQueue();
        queue.setCourtId(dto.courtId());
        queue.setUserId(userId);
        queue.setResvDate(dto.resvDate());
        queue.setStartSlot(dto.startSlot());
        queue.setEndSlot(dto.endSlot());
        queue.setStatus(Status.QUEUE_WAITING);
        queueMapper.insert(queue);

        long ahead = queueMapper.selectCount(Wrappers.<WaitingQueue>lambdaQuery()
                .eq(WaitingQueue::getCourtId, dto.courtId())
                .eq(WaitingQueue::getResvDate, dto.resvDate())
                .eq(WaitingQueue::getStatus, Status.QUEUE_WAITING)
                .lt(WaitingQueue::getId, queue.getId()));
        Map<String, Object> map = new HashMap<>(4);
        map.put("id", queue.getId());
        map.put("position", ahead + 1);
        return map;
    }

    public List<Map<String, Object>> my(Long userId) {
        List<WaitingQueue> list = queueMapper.selectList(Wrappers.<WaitingQueue>lambdaQuery()
                .eq(WaitingQueue::getUserId, userId)
                .orderByDesc(WaitingQueue::getId));
        List<Long> linked = list.stream()
                .filter(q -> q.getStatus() == Status.QUEUE_CONFIRMED && q.getReservationId() != null)
                .map(WaitingQueue::getReservationId).distinct().toList();
        java.util.Set<Long> payable = linked.isEmpty() ? java.util.Set.of() :
                reservationMapper.selectList(Wrappers.<Reservation>lambdaQuery()
                        .select(Reservation::getId)
                        .in(Reservation::getId, linked)
                        .eq(Reservation::getStatus, Status.RESV_PENDING_PAY))
                        .stream().map(Reservation::getId).collect(Collectors.toSet());
        List<Map<String, Object>> result = new ArrayList<>();
        for (WaitingQueue q : list) {
            VenueCourt court = venueCourtMapper.selectById(q.getCourtId());
            Map<String, Object> map = toMap(q, court);
            long ahead = queueMapper.selectCount(Wrappers.<WaitingQueue>lambdaQuery()
                    .eq(WaitingQueue::getCourtId, q.getCourtId())
                    .eq(WaitingQueue::getResvDate, q.getResvDate())
                    .eq(WaitingQueue::getStatus, Status.QUEUE_WAITING)
                    .lt(WaitingQueue::getId, q.getId()));
            map.put("position", ahead + 1);
            // 已生成待支付预约的候补：前端据此显示「去支付」
            map.put("reservationId", q.getReservationId());
            map.put("canPay", q.getStatus() == Status.QUEUE_CONFIRMED && q.getReservationId() != null
                    && payable.contains(q.getReservationId()));
            result.add(map);
        }
        return result;
    }

    /**
     * 候补确认：生成「待支付」预约（不占位），随后由用户走正常支付，支付成功才占位。
     * 若确认后未在支付时限内付款，预约超时会联动候补顺延下一位。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> confirm(Long userId, Long id) {
        WaitingQueue queue = mustGetOwned(userId, id);
        if (queue.getStatus() != Status.QUEUE_NOTIFIED) {
            throw new BizException(ResultCode.WINDOWS_ERROR, "当前候补状态不可确认");
        }
        if (queue.getExpireTime() == null || !queue.getExpireTime().isAfter(LocalDateTime.now())) {
            throw new BizException(ResultCode.TIME_WINDOW, "递补确认已超时，机会已顺延");
        }
        Reservation resv = reservationService.createPending(userId, queue.getCourtId(), queue.getResvDate(),
                queue.getStartSlot(), queue.getEndSlot(), Status.SOURCE_SINGLE, null, "候补递补生成", List.of(userId));
        boolean needPay = resv.getStatus() == Status.RESV_PENDING_PAY;
        queue.setStatus(Status.QUEUE_CONFIRMED);
        queue.setReservationId(resv.getId());
        queueMapper.updateById(queue);
        noticeService.push(userId, NoticeTypes.RESV_CREATED, needPay ? "递补成功，请完成支付" : "递补成功",
                needPay
                        ? "候补递补已生成预约单 " + resv.getResvNo() + "，请尽快支付；支付成功后场地才会为你保留"
                        : "候补递补成功，已生成预约单 " + resv.getResvNo(),
                "RESERVATION", resv.getId());
        Map<String, Object> map = new HashMap<>(6);
        map.put("reservationId", resv.getId());
        map.put("resvNo", resv.getResvNo());
        map.put("status", resv.getStatus());
        map.put("needPay", needPay);
        map.put("amount", resv.getAmount());
        return map;
    }

    /** 支付成功后调用：把关联的候补记录标记为已完成（幂等） */
    @Transactional(rollbackFor = Exception.class)
    public void confirmByReservation(Long reservationId) {
        WaitingQueue q = queueMapper.selectOne(Wrappers.<WaitingQueue>lambdaQuery()
                .eq(WaitingQueue::getReservationId, reservationId)
                .last("limit 1"));
        if (q == null || q.getStatus() == Status.QUEUE_CONFIRMED) {
            return;
        }
        q.setStatus(Status.QUEUE_CONFIRMED);
        queueMapper.updateById(q);
    }

    /**
     * 递补生成的预约失效（支付时被抢先 / 支付超时）：候补记录置为过期并顺延下一位。
     */
    @Transactional(rollbackFor = Exception.class)
    public void invalidateByReservation(Long reservationId, String reason) {
        WaitingQueue q = queueMapper.selectOne(Wrappers.<WaitingQueue>lambdaQuery()
                .eq(WaitingQueue::getReservationId, reservationId)
                .last("limit 1"));
        if (q == null || q.getStatus() == Status.QUEUE_EXPIRED || q.getStatus() == Status.QUEUE_CANCELLED) {
            return;
        }
        q.setStatus(Status.QUEUE_EXPIRED);
        queueMapper.updateById(q);
        noticeService.push(q.getUserId(), NoticeTypes.ADMIN_NOTICE, "候补递补机会已失效",
                reason + "，候补机会将顺延给下一位", "QUEUE", q.getId());
        tryPromote(q.getCourtId(), q.getResvDate(), q.getStartSlot(), q.getEndSlot());
    }

    @Transactional(rollbackFor = Exception.class)
    public void cancel(Long userId, Long id) {
        WaitingQueue queue = mustGetOwned(userId, id);
        if (queue.getStatus() == Status.QUEUE_CONFIRMED) {
            throw new BizException(ResultCode.WINDOWS_ERROR, "已生成预约，请到我的预约中取消");
        }
        boolean releaseOpportunity = queue.getStatus() == Status.QUEUE_NOTIFIED;
        queue.setStatus(Status.QUEUE_CANCELLED);
        queueMapper.updateById(queue);
        if (releaseOpportunity) {
            tryPromote(queue.getCourtId(), queue.getResvDate(), queue.getStartSlot(), queue.getEndSlot());
        }
    }

    /**
     * 槽位释放后调用：通知最靠前的、时段被覆盖的候补用户（10 分钟内确认）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void tryPromote(Long courtId, LocalDate date, int startSlot, int endSlot) {
        List<WaitingQueue> candidates = queueMapper.selectList(Wrappers.<WaitingQueue>lambdaQuery()
                .eq(WaitingQueue::getCourtId, courtId)
                .eq(WaitingQueue::getResvDate, date)
                .eq(WaitingQueue::getStatus, Status.QUEUE_WAITING)
                .orderByAsc(WaitingQueue::getId));
        int holdMinutes = configService.getInt(ConfigKeys.QUEUE_HOLD_MINUTES, 10);
        for (WaitingQueue q : candidates) {
            if (q.getStartSlot() >= startSlot && q.getEndSlot() <= endSlot) {
                q.setStatus(Status.QUEUE_NOTIFIED);
                q.setExpireTime(LocalDateTime.now().plusMinutes(holdMinutes));
                queueMapper.updateById(q);
                noticeService.push(q.getUserId(), NoticeTypes.QUEUE_PROMOTED, "候补递补通知",
                        String.format("%s %s~%s 已有空位，请在 %d 分钟内确认，逾期机会顺延给下一位",
                                date, SlotService.slotStartTime(q.getStartSlot()),
                                SlotService.slotStartTime(q.getEndSlot()), holdMinutes),
                        "QUEUE", q.getId());
                return;
            }
        }
    }

    /** 定时任务：递补确认超时 -> 过期并顺延下一位 */
    @Transactional(rollbackFor = Exception.class)
    public int expireTimeout() {
        List<WaitingQueue> list = queueMapper.selectList(Wrappers.<WaitingQueue>lambdaQuery()
                .eq(WaitingQueue::getStatus, Status.QUEUE_NOTIFIED)
                .lt(WaitingQueue::getExpireTime, LocalDateTime.now())
                .last("limit 100 FOR UPDATE"));
        for (WaitingQueue q : list) {
            q.setStatus(Status.QUEUE_EXPIRED);
            queueMapper.updateById(q);
            noticeService.push(q.getUserId(), NoticeTypes.ADMIN_NOTICE, "递补机会已过期",
                    "您未在时限内确认，候补机会已顺延给下一位", "QUEUE", q.getId());
            tryPromote(q.getCourtId(), q.getResvDate(), q.getStartSlot(), q.getEndSlot());
        }
        return list.size();
    }

    // ------------------------------------------------------- 管理端接口 ----

    /** 管理端：分页查看全部候补记录（含排位），供管理端候补监控页使用 */
    public PageResult<Map<String, Object>> adminPage(Integer status, Long courtId, LocalDate date,
                                                     long pageNum, long pageSize) {
        Page<WaitingQueue> page = queueMapper.selectPage(new Page<>(pageNum, pageSize),
                Wrappers.<WaitingQueue>lambdaQuery()
                        .eq(status != null, WaitingQueue::getStatus, status)
                        .eq(courtId != null, WaitingQueue::getCourtId, courtId)
                        .eq(date != null, WaitingQueue::getResvDate, date)
                        .orderByAsc(WaitingQueue::getId));
        List<Long> courtIds = page.getRecords().stream().map(WaitingQueue::getCourtId).distinct().toList();
        Map<Long, VenueCourt> courts = courtIds.isEmpty() ? Map.of()
                : venueCourtMapper.selectBatchIds(courtIds).stream()
                .collect(Collectors.toMap(VenueCourt::getId, c -> c));
        List<Long> userIds = page.getRecords().stream().map(WaitingQueue::getUserId).distinct().toList();
        Map<Long, String> names = userIds.isEmpty() ? Map.of()
                : sysUserMapper.selectBatchIds(userIds).stream().collect(Collectors.toMap(
                SysUser::getId,
                u -> StringUtils.hasText(u.getNickname()) ? u.getNickname() : u.getUsername(),
                (a, b) -> a));
        return PageResult.of(page, q -> {
            Map<String, Object> map = toMap(q, courts.get(q.getCourtId()));
            map.put("userName", names.get(q.getUserId()));
            if (q.getStatus() == Status.QUEUE_WAITING) {
                long ahead = queueMapper.selectCount(Wrappers.<WaitingQueue>lambdaQuery()
                        .eq(WaitingQueue::getCourtId, q.getCourtId())
                        .eq(WaitingQueue::getResvDate, q.getResvDate())
                        .eq(WaitingQueue::getStatus, Status.QUEUE_WAITING)
                        .lt(WaitingQueue::getId, q.getId()));
                map.put("position", ahead + 1);
            }
            return map;
        });
    }

    private WaitingQueue mustGetOwned(Long userId, Long id) {
        WaitingQueue queue = queueMapper.selectOne(Wrappers.<WaitingQueue>lambdaQuery()
                .eq(WaitingQueue::getId, id).last("FOR UPDATE"));
        if (queue == null) {
            throw new BizException(ResultCode.NOT_FOUND, "候补记录不存在");
        }
        if (!queue.getUserId().equals(userId)) {
            throw new BizException(ResultCode.NOT_OWNER);
        }
        return queue;
    }

    private Map<String, Object> toMap(WaitingQueue q, VenueCourt court) {
        Map<String, Object> map = new HashMap<>(12);
        map.put("id", q.getId());
        map.put("courtId", q.getCourtId());
        map.put("courtName", court == null ? null : court.getName());
        map.put("resvDate", q.getResvDate());
        map.put("startSlot", q.getStartSlot());
        map.put("endSlot", q.getEndSlot());
        map.put("startTime", SlotService.slotStartTime(q.getStartSlot()));
        map.put("endTime", SlotService.slotStartTime(q.getEndSlot()));
        map.put("status", q.getStatus());
        map.put("expireTime", q.getExpireTime());
        map.put("reservationId", q.getReservationId());
        map.put("createTime", q.getCreateTime());
        return map;
    }
}
