CREATE TABLE IF NOT EXISTS installation(dataset_id UUID PRIMARY KEY, application VARCHAR NOT NULL);
CREATE TABLE IF NOT EXISTS accounts(
  id INT PRIMARY KEY, username VARCHAR UNIQUE NOT NULL, salt VARCHAR NOT NULL,
  verifier VARCHAR NOT NULL, user_role VARCHAR NOT NULL, enabled BOOLEAN NOT NULL
);
ALTER TABLE accounts ADD COLUMN IF NOT EXISTS revision BIGINT DEFAULT 0 NOT NULL;
CREATE TABLE IF NOT EXISTS students(
  id INT PRIMARY KEY, student_id VARCHAR UNIQUE, full_name VARCHAR, email VARCHAR, phone VARCHAR,
  college VARCHAR, major VARCHAR, grade INT, remark VARCHAR, owner_id INT REFERENCES accounts(id)
);
CREATE TABLE IF NOT EXISTS projects(
  project_id VARCHAR PRIMARY KEY, title VARCHAR, leader VARCHAR, organization VARCHAR,
  description VARCHAR, published BOOLEAN, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, status VARCHAR
);
ALTER TABLE projects ADD COLUMN IF NOT EXISTS catalog_visible BOOLEAN DEFAULT FALSE NOT NULL;
CREATE TABLE IF NOT EXISTS membership(
  project_id VARCHAR REFERENCES projects(project_id), user_id INT REFERENCES accounts(id),
  member_role VARCHAR, PRIMARY KEY(project_id,user_id)
);
CREATE TABLE IF NOT EXISTS notices(id INT PRIMARY KEY, title VARCHAR);
