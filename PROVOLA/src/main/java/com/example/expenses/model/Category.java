package com.example.expenses.model;

import java.util.ArrayList;
import java.util.List;

/** A node in the category tree (type is INCOME or EXPENSE; children share the parent's type). */
public class Category {

    public long id;
    public Long parentId;
    public String name;
    public String type;

    // Filled by CategoryService when the tree is built
    public List<Category> children = new ArrayList<>();
    public int depth;
    public String path;
    /** Sum (cents) of transactions attached directly to this category. */
    public long own;
    /** Sum (cents) of this category and all its descendants. */
    public long total;

    public long getId() {
        return id;
    }

    public Long getParentId() {
        return parentId;
    }

    public String getName() {
        return name;
    }

    public String getType() {
        return type;
    }

    public List<Category> getChildren() {
        return children;
    }

    public int getDepth() {
        return depth;
    }

    public String getPath() {
        return path;
    }

    public long getOwn() {
        return own;
    }

    public long getTotal() {
        return total;
    }
}
