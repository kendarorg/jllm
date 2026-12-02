package com.example.expensetracker.model;

import javax.persistence.*;
import java.util.List;

@Entity
public class ExpenseCategory {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String name;
    @ManyToOne
    @JoinColumn(name = "parent_id")
    private ExpenseCategory parent;
    @OneToMany(mappedBy = "parent")
    private List<ExpenseCategory> children;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public ExpenseCategory getParent() { return parent; }
    public void setParent(ExpenseCategory parent) { this.parent = parent; }
    public List<ExpenseCategory> getChildren() { return children; }
    public void setChildren(List<ExpenseCategory> children) { this.children = children; }
}