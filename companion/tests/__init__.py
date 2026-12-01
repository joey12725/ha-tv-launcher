import logging

# Keep expected warning logs out of test output (assertLogs still captures).
logging.getLogger("companion").addHandler(logging.NullHandler())
