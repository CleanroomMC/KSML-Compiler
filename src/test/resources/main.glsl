// @import math

#version 120
#extension extension_1 : enable
#extension extension_2 : enable

#extension extension_3 : enable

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
