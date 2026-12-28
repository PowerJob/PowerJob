package tech.powerjob.server.initializer;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;
import tech.powerjob.common.utils.CommonUtils;
import tech.powerjob.server.extension.LockService;
import tech.powerjob.server.persistence.remote.model.SundryDO;
import tech.powerjob.server.persistence.remote.repository.SundryRepository;

import javax.annotation.Resource;
import java.util.Date;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * 新系统初始化器
 *
 * @author tjq
 * @since 2023/9/5
 */
@Slf4j
@Component
public class NewSystemInitializer implements CommandLineRunner {


    private static final String LOCK_PREFIX = "sys_init_lock_";

    private static final int MAX_LOCK_TIME = 5000;


    @Resource
    private LockService lockService;
    @Resource
    private SundryRepository sundryRepository;
    @Resource
    private SystemInitializeService systemInitializeService;

    private static final String SUNDRY_PKEY = "sys_initialize";

    @Override
    public void run(String... args) throws Exception {
        // 仅使用集群锁保证多节点场景下初始化序列串行执行（满足步骤间依赖，如 default_app 依赖 namespace），
        // 不再依赖 goal_init_system 这个“总标记”来决定是否跳过初始化。
        // 【历史问题】旧实现将整个初始化块包在 clusterInit(GOAL_INIT_LOCK) 中，一旦 sundry 表写入 goal_init_system，
        // 后续版本新增的初始化步骤（如 GOAL_INIT_DEFAULT_APP）在老环境中会被整体跳过，导致 default_app 永远不会执行、app_info 无初始化数据。
        // 各步骤自身的幂等性由各自的 sundry 标记（goal_init_xxx）保证，新增步骤只要 sundry 中无对应标记即可正常执行。
        clusterInitInLock(SystemInitializeService.GOAL_INIT_LOCK, () -> {
            clusterInit(SystemInitializeService.GOAL_INIT_ADMIN, Void -> systemInitializeService.initAdmin());
            clusterInit(SystemInitializeService.GOAL_INIT_NAMESPACE, Void -> systemInitializeService.initNamespace());
            clusterInit(SystemInitializeService.GOAL_INIT_DEFAULT_APP, Void -> systemInitializeService.initDefaultApp());
            clusterInit(SystemInitializeService.GOAL_INIT_TEST_ENV, Void -> systemInitializeService.initTrialEnv());
        });
    }

    /**
     * 在集群锁保护下执行初始化序列（不写入/校验总标记，避免后续新增步骤被永久跳过）。
     * 通过自旋获取集群锁，保证同一时刻仅有一个节点执行完整初始化序列，从而满足步骤间依赖关系。
     *
     * @param name     锁标识
     * @param initFunc 初始化序列
     */
    private void clusterInitInLock(String name, Runnable initFunc) {
        String lockName = LOCK_PREFIX.concat(name);
        boolean locked = false;
        try {
            // 自旋获取集群锁；锁具备超时释放能力（MAX_LOCK_TIME），不会因节点异常而死锁
            while (!(locked = lockService.tryLock(lockName, MAX_LOCK_TIME))) {
                log.info("[NewSystemInitializer] waiting for cluster lock[{}] to run the initialize sequence", lockName);
                CommonUtils.easySleep(277);
            }
            log.info("[NewSystemInitializer] acquire cluster lock[{}] successfully, start the initialize sequence", lockName);
            initFunc.run();
        } finally {
            if (locked) {
                lockService.unlock(lockName);
            }
        }
    }

    private void clusterInit(String name, Consumer<Void> initFunc) {

        Optional<SundryDO> sundryOpt = sundryRepository.findByPkeyAndSkey(SUNDRY_PKEY, name);
        if (sundryOpt.isPresent()) {
            log.info("[NewSystemInitializer] already initialized, skip: {}", name);
            return;
        }

        String lockName = LOCK_PREFIX.concat(name);

        while (true) {
            try {

                boolean lockStatus = lockService.tryLock(lockName, MAX_LOCK_TIME);

                // 无论是否拿到锁，都重现检测一次，如果已完成初始化，则直接 return
                Optional<SundryDO> sundryOpt2 = sundryRepository.findByPkeyAndSkey(SUNDRY_PKEY, name);
                if (sundryOpt2.isPresent()) {
                    log.info("[NewSystemInitializer] other server finished initialize, skip process: {}", name);
                    break;
                }

                if (!lockStatus) {
                    CommonUtils.easySleep(277);
                    continue;
                }

                log.info("[NewSystemInitializer] try to initialize: {}", name);
                initFunc.accept(null);
                log.info("[NewSystemInitializer] initialize [{}] successfully!", name);

                // 写入初始化成功标记
                SundryDO sundryDO = new SundryDO();
                sundryDO.setPkey(SUNDRY_PKEY);
                sundryDO.setSkey(name);
                sundryDO.setContent("A");
                sundryDO.setGmtCreate(new Date());
                sundryRepository.saveAndFlush(sundryDO);
                log.info("[NewSystemInitializer] write initialized tag successfully: {}", sundryDO);

                break;
            } finally {
                lockService.unlock(lockName);
            }
        }

    }
}
