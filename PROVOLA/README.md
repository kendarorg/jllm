# Expenses

Simple multi-user personal expenses/income tracker: Spring Boot 2.7, Thymeleaf, Spring Security (form login),
plain JDBC on SQLite, Chart.js (served from a webjar, no CDN).

## Run

Requires Java 11+ and Maven.

```
mvn spring-boot:run
```

or `mvn package` then `java -jar target/expenses-0.0.1-SNAPSHOT.jar`.
Open http://localhost:8080, click **Register**, then log in. The SQLite database file `expenses.db`
is created in the working directory (change it in `src/main/resources/application.properties`).

## Features

- Users register themselves (passwords stored as BCrypt); every user only sees their own data.
- Category **tree** for expenses and incomes, any depth (add, rename, delete sub-categories).
  A new user gets a starter tree. A category can be deleted only if it and its sub-categories have no transactions.
- Transactions: add / edit / delete, filter by period, type and category (a category filter includes its sub-categories).
- Dashboard for a chosen period: totals, expense and income doughnut charts with click-to-drill-down
  through the tree, income-vs-expense bars per month, and the category tree with rolled-up totals.

## Tests

`mvn test` (uses `target/test-expenses.db`).
