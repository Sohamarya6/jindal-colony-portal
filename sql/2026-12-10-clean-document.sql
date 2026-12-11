-- Monthly cleanliness check of a quarter (photo + up to 3 co-occupants), used by the mobile API (/service/cleanDocumentUpload).
CREATE TABLE IF NOT EXISTS clean_document (
  clean_pk_id int NOT NULL AUTO_INCREMENT,
  created_date datetime DEFAULT NULL,
  emp_id_1 varchar(255) DEFAULT NULL,
  emp_id_2 varchar(255) DEFAULT NULL,
  emp_id_3 varchar(255) DEFAULT NULL,
  emp_mail_1 varchar(255) DEFAULT NULL,
  emp_mail_2 varchar(255) DEFAULT NULL,
  emp_mail_3 varchar(255) DEFAULT NULL,
  file_name varchar(255) DEFAULT NULL,
  file_path varchar(2000) DEFAULT NULL,
  my_emp_id varchar(255) DEFAULT NULL,
  my_emp_mail varchar(255) DEFAULT NULL,
  PRIMARY KEY (clean_pk_id),
  KEY idx_clean_my_emp (my_emp_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
