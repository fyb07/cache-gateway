create table if not exists article (
    id         bigint       not null primary key,
    title      varchar(200) not null,
    content    text         not null,
    updated_at bigint       not null
);
