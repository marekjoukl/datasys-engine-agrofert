CREATE TABLE customers (c_name STRING, c_city STRING);
CREATE TABLE orders (o_orderkey LONG, o_custname STRING, o_quantity LONG);
CREATE TABLE shipments (s_shipkey LONG, s_custname STRING, s_weight DOUBLE);
COPY customers FROM 'input/customers.csv';
COPY orders FROM 'input/orders.csv';
COPY shipments FROM 'input/shipments.csv';
