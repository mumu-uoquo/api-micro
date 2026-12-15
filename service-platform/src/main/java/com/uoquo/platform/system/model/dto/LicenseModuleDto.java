package com.uoquo.platform.system.model.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.ArrayList;
import java.util.List;

/**
 * 授权模块树节点DTO
 */
@Schema(description = "授权模块树节点")
public class LicenseModuleDto {

    @Schema(description = "模块ID")
    private String id;

    @Schema(description = "父模块ID（顶级为空字符串）")
    private String parentId;

    @Schema(description = "模块名称")
    private String moduleName;

    @Schema(description = "备注")
    private String description;

    @Schema(description = "显示顺序")
    private Integer sortIdx;

    @Schema(description = "下级模块")
    private List<LicenseModuleDto> children = new ArrayList<>();

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getParentId() {
        return parentId;
    }

    public void setParentId(String parentId) {
        this.parentId = parentId;
    }

    public String getModuleName() {
        return moduleName;
    }

    public void setModuleName(String moduleName) {
        this.moduleName = moduleName;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public Integer getSortIdx() {
        return sortIdx;
    }

    public void setSortIdx(Integer sortIdx) {
        this.sortIdx = sortIdx;
    }

    public List<LicenseModuleDto> getChildren() {
        return children;
    }

    public void setChildren(List<LicenseModuleDto> children) {
        this.children = children;
    }
}
