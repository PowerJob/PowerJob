package tech.powerjob.server.persistence.remote.repository;

import tech.powerjob.server.persistence.remote.model.JobInfoDO;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import javax.transaction.Transactional;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Set;

/**
 * JobInfo 数据访问层
 *
 * @author tjq
 * @since 2020/4/1
 */
public interface JobInfoRepository extends JpaRepository<JobInfoDO, Long>, JpaSpecificationExecutor<JobInfoDO> {


    /**
     * 调度专用
     */
    List<JobInfoDO> findByAppIdInAndStatusAndTimeExpressionTypeAndNextTriggerTimeLessThanEqual(List<Long> appIds, int status, int timeExpressionType, long time);

    /**
     * 推进下次触发时间（PowerScheduleService专用），仅当任务的状态和触发时间都没有变化时生效
     *
     * @param id              任务 ID
     * @param triggerTime     本次触发时间
     * @param nextTriggerTime 下次触发时间
     * @param oldStatus       旧状态
     * @param status          新状态
     * @param modifyTime      更新时间
     * @return 更新记录数量
     */
    @Transactional(rollbackOn = Exception.class)
    @Modifying
    @Query(value = "update JobInfoDO set nextTriggerTime = :nextTriggerTime, status = :status, gmtModified = :modifyTime where id = :id and status = :oldStatus and nextTriggerTime = :triggerTime")
    int updateNextTriggerTime(@Param("id") long id, @Param("triggerTime") long triggerTime, @Param("nextTriggerTime") long nextTriggerTime, @Param("oldStatus") int oldStatus, @Param("status") int status, @Param("modifyTime") Date modifyTime);

    @Query(value = "select id from JobInfoDO where appId in ?1 and status = ?2 and timeExpressionType in ?3")
    List<Long> findByAppIdInAndStatusAndTimeExpressionTypeIn(List<Long> appIds, int status, List<Integer> timeTypes);

    Page<JobInfoDO> findByAppIdAndStatusNot(Long appId, int status, Pageable pageable);

    Page<JobInfoDO> findByAppIdAndJobNameLikeAndStatusNot(Long appId, String condition, int status, Pageable pageable);


    /**
     * 校验工作流包含的任务
     * @param appId APP ID
     * @param statusSet 状态列表
     * @param jobIds 任务ID
     * @return 数量
     */
    long countByAppIdAndStatusInAndIdIn(Long appId, Set<Integer> statusSet , Set<Long> jobIds);

    long countByAppIdAndStatusNot(long appId, int status);

    List<JobInfoDO> findByAppId(Long appId);

    List<JobInfoDO> findByIdIn(Collection<Long> jobIds);

}
