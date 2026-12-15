package com.uoquo.platform.system.service;

import com.uoquo.mybatis.page.PageResult;
import com.uoquo.platform.system.model.dto.LicenseInfoDto;
import com.uoquo.platform.system.model.dto.LicenseRecordDto;
import com.uoquo.platform.system.model.param.LicenseImportParam;
import com.uoquo.platform.system.model.param.LicenseRecordPageParam;

import java.util.List;

/**
 * License 相关服务
 */
public interface LicenseService {

    /**
     * 获取机器码
     *
     * @return 机器码
     */
    String getMachineCode();

    /**
     * 导入 license（保存至本地，并插入导入记录）
     *
     * @param param license 导入参数
     */
    void importLicense(LicenseImportParam param);

    /**
     * 分页查询 License 导入记录（倒序，无过滤条件）
     *
     * @param param 分页参数
     * @return 分页结果
     */
    PageResult<LicenseRecordDto> listRecordByPage(LicenseRecordPageParam param);

    /**
     * 获取当前授权详情（结合数据库最新授权记录组装）
     *
     * @return 授权详情，未导入过授权时返回空对象
     */
    LicenseInfoDto getLicenseInfo();

    /**
     * 计算传入菜单ID与授权文件 menuIds 的交集
     *
     * @param menuIds 待过滤的菜单ID列表
     * @return 授权文件中包含的菜单ID，保持传入顺序并去重；无授权信息时返回空列表
     */
    List<String> intersectMenuIds(List<String> menuIds);
}
