// @import math

#version 120

#define CALL(x) math.add_checked(x, 2, true)

void test()
{

}

#define TEST 1

void main()
{
#ifdef TEST_1
#ifdef TEST_2
    int sum1 = CALL(1);
    int sum2 = math.add_checked(1, 2, true);
#endif
#endif
}
