-- Tables used by the mobile API's OTP login and the cross-plant cleanliness check (as in the old project).
CREATE TABLE IF NOT EXISTS mobile_otp (
  mobile_user_pk_id INT NOT NULL AUTO_INCREMENT,
  mobile_User_pin VARCHAR(10) DEFAULT NULL,
  user_fk_id INT DEFAULT NULL,
  mobile_no VARCHAR(20) DEFAULT NULL,
  otp_created_date DATETIME DEFAULT NULL,
  PRIMARY KEY (mobile_user_pk_id),
  KEY idx_mobile_otp_no (mobile_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS global_user (
  user_pk_id INT NOT NULL AUTO_INCREMENT,
  user_id VARCHAR(255) DEFAULT NULL, first_name VARCHAR(255) DEFAULT NULL, last_name VARCHAR(255) DEFAULT NULL,
  password VARCHAR(255) DEFAULT NULL, emp_code VARCHAR(100) DEFAULT NULL, global_id VARCHAR(100) DEFAULT NULL,
  DOJ VARCHAR(50) DEFAULT NULL, DOG VARCHAR(50) DEFAULT NULL, gender VARCHAR(20) DEFAULT NULL, marital_status VARCHAR(30) DEFAULT NULL,
  mobile VARCHAR(30) DEFAULT NULL, mail_otp VARCHAR(20) DEFAULT NULL, phone VARCHAR(30) DEFAULT NULL, ext_no VARCHAR(30) DEFAULT NULL,
  hod_name VARCHAR(255) DEFAULT NULL, hod_emailId VARCHAR(255) DEFAULT NULL, department_fk_id VARCHAR(50) DEFAULT NULL,
  designation_fk_id VARCHAR(50) DEFAULT NULL, company_fk_id VARCHAR(50) DEFAULT NULL, location_name VARCHAR(255) DEFAULT NULL,
  spouse_mobile VARCHAR(30) DEFAULT NULL, flag VARCHAR(20) DEFAULT NULL, created_date DATETIME DEFAULT NULL, created_by VARCHAR(100) DEFAULT NULL,
  modify_date DATETIME DEFAULT NULL, modify_by VARCHAR(100) DEFAULT NULL, image_path VARCHAR(500) DEFAULT NULL,
  is_deleted INT NOT NULL DEFAULT 0, user_status INT DEFAULT NULL,
  PRIMARY KEY (user_pk_id), KEY idx_global_id (global_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
