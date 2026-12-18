-- pg-mock 은 벤더마다 자기 DB 를 쓴다. 결제 서버는 이 DB 에 접속하지 않는다.
CREATE DATABASE pgmock_a;
CREATE DATABASE pgmock_b;
