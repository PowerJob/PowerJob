package tech.powerjob.server.core.workflow;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.NonTransientDataAccessResourceException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tech.powerjob.server.persistence.remote.model.WorkflowInstanceInfoDO;
import tech.powerjob.server.persistence.remote.repository.WorkflowInstanceInfoRepository;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 修改工作流实例的统一入口
 * <p>
 * 工作流实例的修改都是"读取 DAG（或上下文）、修改、整行写回"。主备切换期间，新旧 server 会同时处理同一个工作流实例，而 UseCacheLock 只在本机内有效，
 * 后写入的一方会覆盖先写入的一方。因此统一在事务中锁定数据库记录后再读取，使各 server 的修改依次执行，期间创建的任务实例也随事务一起提交或回滚。
 * <p>
 * 派发任务、通知上层工作流、报警等操作需要通过 {@link #afterCommit(Runnable)} 在事务提交后执行，否则 worker 上报状态时可能还查询不到任务实例。
 * 唯一的例外是停止、重试嵌套工作流：子工作流实例需要与上层工作流同时生效，因此在上层工作流的事务中锁定并修改，加锁顺序固定为先上层后子工作流。
 *
 * @author Echo009
 * @since 2026/12/26
 */
@Slf4j
@Component
public class WorkflowInstanceUpdater {

    private final TransactionTemplate transactionTemplate;

    private final WorkflowInstanceInfoRepository workflowInstanceInfoRepository;

    /**
     * 当前线程的事务提交后需要执行的操作，不为 null 代表处于事务中
     */
    private final ThreadLocal<List<Runnable>> afterCommitActions = new ThreadLocal<>();

    public WorkflowInstanceUpdater(PlatformTransactionManager transactionManager, WorkflowInstanceInfoRepository workflowInstanceInfoRepository) {
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.workflowInstanceInfoRepository = workflowInstanceInfoRepository;
    }

    /**
     * 在事务中执行，抛出异常则回滚，期间通过 {@link #afterCommit(Runnable)} 提交的操作在事务提交后执行。不允许嵌套调用
     *
     * @param action 需要在事务中执行的逻辑
     * @return 执行结果
     */
    public <T> T executeInTransaction(Supplier<T> action) {
        if (afterCommitActions.get() != null) {
            throw new IllegalStateException("can't update a workflow instance inside another update");
        }
        List<Runnable> actions = new ArrayList<>();
        afterCommitActions.set(actions);
        T result;
        try {
            result = transactionTemplate.execute(status -> action.get());
        } finally {
            afterCommitActions.remove();
        }
        actions.forEach(this::runSafely);
        return result;
    }

    /**
     * 锁定并修改工作流实例，抛出异常则回滚。不允许嵌套调用，避免各 server 以不同的顺序持有多个锁
     *
     * @param wfInstanceId 工作流实例 ID
     * @param action       修改逻辑，参数为锁定后读取的工作流实例
     */
    public void update(Long wfInstanceId, Consumer<WorkflowInstanceInfoDO> action) {
        executeInTransaction(() -> {
            Optional<WorkflowInstanceInfoDO> wfInstanceOpt = workflowInstanceInfoRepository.findWithLockByWfInstanceId(wfInstanceId);
            if (!wfInstanceOpt.isPresent()) {
                log.error("[WorkflowInstanceUpdater] can't find metadata by workflowInstanceId({}).", wfInstanceId);
                return null;
            }
            action.accept(wfInstanceOpt.get());
            return null;
        });
    }

    /**
     * 锁定并修改工作流实例，修改逻辑本身失败则回滚，并在新的事务中处理失败
     * <p>
     * 无法获取锁、连接中断、事务提交失败等异常只说明数据库暂时不可用，不代表修改逻辑失败，会直接抛出
     *
     * @param wfInstanceId 工作流实例 ID
     * @param action       修改逻辑，参数为锁定后读取的工作流实例
     * @param onFailure    失败处理逻辑，参数为重新锁定后读取的工作流实例，其状态可能已经被其他 server 修改
     */
    public void update(Long wfInstanceId, Consumer<WorkflowInstanceInfoDO> action, BiConsumer<WorkflowInstanceInfoDO, Exception> onFailure) {
        AtomicReference<RuntimeException> failure = new AtomicReference<>();
        try {
            update(wfInstanceId, wfInstance -> {
                try {
                    action.accept(wfInstance);
                } catch (TransientDataAccessException | NonTransientDataAccessResourceException e) {
                    throw e;
                } catch (RuntimeException e) {
                    failure.set(e);
                    throw e;
                }
            });
        } catch (RuntimeException e) {
            // 回滚失败时抛出的是另一个异常，说明连接已经中断，此时修改逻辑的异常也是由此导致的
            if (e != failure.get()) {
                throw e;
            }
            update(wfInstanceId, wfInstance -> onFailure.accept(wfInstance, e));
        }
    }

    /**
     * 在当前事务提交后执行，不处于事务中则立即执行。单个操作失败不影响其他操作，未能派发的任务、未能同步的上层工作流由 InstanceStatusCheckService 恢复
     * <p>
     * 不使用 TransactionSynchronization#afterCommit：回调时原事务的资源尚未释放，期间的写操作会加入已经提交的事务而丢失
     */
    public void afterCommit(Runnable action) {
        List<Runnable> actions = afterCommitActions.get();
        if (actions == null) {
            runSafely(action);
        } else {
            actions.add(action);
        }
    }

    private void runSafely(Runnable action) {
        try {
            action.run();
        } catch (Exception e) {
            log.error("[WorkflowInstanceUpdater] the workflow instance has been updated, but a following action failed.", e);
        }
    }
}
