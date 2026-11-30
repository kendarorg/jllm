package com.example.expenses.model;

/** One income or expense record. The type comes from its category. */
public class Tx {

    public long id;
    public long categoryId;
    public String categoryName;
    public String categoryPath;
    public String type;
    public String date;
    public long amountCents;
    public String description;

    public long getId() {
        return id;
    }

    public long getCategoryId() {
        return categoryId;
    }

    public String getCategoryName() {
        return categoryName;
    }

    public String getCategoryPath() {
        return categoryPath;
    }

    public String getType() {
        return type;
    }

    public String getDate() {
        return date;
    }

    public long getAmountCents() {
        return amountCents;
    }

    public String getDescription() {
        return description;
    }
}
