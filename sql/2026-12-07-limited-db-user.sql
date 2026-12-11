-- Limited MySQL account for the portal (replaces root). Run once as root; replace CHANGE_ME with a long
-- random password and put the same password in Tomcat's conf/Catalina/localhost/jindal-portal.xml.
-- Data rights only on the portal database: no DROP/ALTER/CREATE/GRANT/FILE, no other databases.
-- Schema changes (files in sql/) are still run by an administrator as root.
CREATE USER IF NOT EXISTS 'jindal_portal'@'localhost' IDENTIFIED BY 'CHANGE_ME';
GRANT SELECT, INSERT, UPDATE, DELETE ON cmpdb_anguldb.* TO 'jindal_portal'@'localhost';
